package com.guardianservices.payments.orchestrator.saga;

import static org.assertj.core.api.Assertions.assertThat;

import com.guardianservices.payments.common.events.EventEnvelope;
import com.guardianservices.payments.orchestrator.support.SagaIntegrationTest;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** The README "Failure scenarios" that involve the orchestrator, one test per row (plus the compensation edges). */
class SagaFailureIT extends SagaIntegrationTest {

    @Autowired MeterRegistry meters;

    private List<String> stepRows(String transferId) {
        return jdbc.queryForList("SELECT step || ':' || direction || ':' || status FROM saga_steps WHERE saga_id = ? "
                + "ORDER BY id", String.class, saga(transferId).sagaId());
    }

    // ---- "Insufficient available balance": HoldFunds rejected, transfer FAILED immediately

    @Test
    void insufficientFundsFailsTheTransferImmediatelyWithNothingToCompensate() {
        String id = start();

        service.onReply(failure(lastCommand(id), "HoldRejected", "INSUFFICIENT_FUNDS"));

        SagaRow saga = saga(id);
        assertThat(saga.status()).isEqualTo(SagaStatus.FAILED);
        assertThat(saga.failureReason()).isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(commandTypes(id)).containsExactly("HoldFunds");                  // no release, no screen, no capture
        assertThat(reportedStatuses(id)).containsExactly("FAILED");
        assertThat(outbox(id, "payments.transfer.status").get(0).payload().get("reason").asText())
                .isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(transferEvents(id, "TransferFailed")).hasSize(1);
        assertThat(transferEvents(id, "TransferFailed").get(0).payload().get("reason").asText())
                .isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(stepRows(id)).containsExactly("HOLD_FUNDS:FORWARD:FAILED");
    }

    // ---- "Credit fails after debit was captured": ReverseCapture, never a delete

    @Test
    void creditFailureAfterCaptureIssuesReverseCaptureAndEndsFailedWithBothLegsRecorded() {
        String id = start();
        reachCredit(id);

        service.onReply(failure(lastCommand(id), "CreditFailed", "ACCOUNT_NOT_FOUND"));

        SagaRow compensating = saga(id);
        assertThat(compensating.status()).isEqualTo(SagaStatus.COMPENSATING);
        assertThat(compensating.step()).isEqualTo(SagaStep.REVERSE_CAPTURE);
        assertThat(lastCommand(id).type()).isEqualTo("ReverseCapture");
        assertThat(reportedStatuses(id)).containsExactly("FUNDS_HELD", "SCREENED", "CAPTURED");   // not failed yet

        assertThat(lastCommand(id).payload().get("endToEndId").asText()).isEqualTo("E2E-" + id.substring(0, 8));
        service.onReply(reply(lastCommand(id), "CaptureReversed"));

        SagaRow done = saga(id);
        assertThat(done.status()).isEqualTo(SagaStatus.FAILED);
        assertThat(done.failureReason()).isEqualTo("CREDIT_FAILED:ACCOUNT_NOT_FOUND");
        assertThat(commandTypes(id)).containsExactly("HoldFunds", "ScreenTransfer", "CaptureHold", "CreditAccount",
                "ReverseCapture");
        assertThat(reportedStatuses(id)).containsExactly("FUNDS_HELD", "SCREENED", "CAPTURED", "FAILED");
        assertThat(transferEvents(id, "TransferFailed").get(0).payload().get("reason").asText())
                .isEqualTo("CREDIT_FAILED:ACCOUNT_NOT_FOUND");
        // the audit shows both legs: the capture and its reversal
        assertThat(stepRows(id)).containsExactly("HOLD_FUNDS:FORWARD:COMPLETED", "SCREEN:FORWARD:COMPLETED",
                "CAPTURE:FORWARD:COMPLETED", "CREDIT:FORWARD:FAILED", "REVERSE_CAPTURE:COMPENSATION:COMPLETED");
        assertThat(transferEvents(id, "TransferCompleted")).isEmpty();
    }

    // ---- screening rejected / capture failed: ReleaseHold

    @Test
    void screeningRejectedReleasesTheHoldThenFails() {
        String id = start();
        succeed(id, "FundsHeld");

        service.onReply(failure(lastCommand(id), "ScreeningRejected", "SANCTIONS_MATCH"));
        assertThat(saga(id).status()).isEqualTo(SagaStatus.COMPENSATING);
        assertThat(lastCommand(id).type()).isEqualTo("ReleaseHold");
        assertThat(lastCommand(id).payload().has("endToEndId")).isFalse();             // releasing posts no entry

        succeed(id, "HoldReleased");

        assertThat(saga(id).status()).isEqualTo(SagaStatus.FAILED);
        assertThat(saga(id).failureReason()).isEqualTo("SCREENING_REJECTED");
        assertThat(commandTypes(id)).containsExactly("HoldFunds", "ScreenTransfer", "ReleaseHold");
        assertThat(reportedStatuses(id)).containsExactly("FUNDS_HELD", "FAILED");
        assertThat(stepRows(id)).containsExactly("HOLD_FUNDS:FORWARD:COMPLETED", "SCREEN:FORWARD:FAILED",
                "RELEASE_HOLD:COMPENSATION:COMPLETED");
    }

    @Test
    void captureFailureReleasesTheHoldThenFails() {
        String id = start();
        succeed(id, "FundsHeld");
        succeed(id, "ScreeningApproved");

        service.onReply(failure(lastCommand(id), "CaptureFailed", "HOLD_NOT_ACTIVE"));
        assertThat(lastCommand(id).type()).isEqualTo("ReleaseHold");
        succeed(id, "HoldReleased");

        assertThat(saga(id).status()).isEqualTo(SagaStatus.FAILED);
        assertThat(saga(id).failureReason()).isEqualTo("CAPTURE_FAILED:HOLD_NOT_ACTIVE");
        assertThat(reportedStatuses(id)).containsExactly("FUNDS_HELD", "SCREENED", "FAILED");
    }

    // ---- "Fraud service returns HOLD": parks in FRAUD_HOLD, funds stay reserved, checker releases or rejects

    @Test
    void aFraudHoldParksTheSagaAndReleaseResumesAtCapture() {
        String id = start();
        succeed(id, "FundsHeld");
        EventEnvelope screen = lastCommand(id);

        service.onReply(reply(screen, "ScreeningHeld"));

        SagaRow paused = saga(id);
        assertThat(paused.status()).isEqualTo(SagaStatus.PAUSED);
        assertThat(paused.step()).isEqualTo(SagaStep.SCREEN);
        assertThat(reportedStatuses(id)).containsExactly("FUNDS_HELD", "FRAUD_HOLD");
        assertThat(commandTypes(id)).containsExactly("HoldFunds", "ScreenTransfer");   // no ReleaseHold: funds stay reserved
        assertThat(transferEvents(id, "TransferFailed")).isEmpty();

        // a checker releases the hold: fraud re-emits ScreeningApproved (same commandId) with releasedBy
        service.onReply(reply(screen, "ScreeningApproved", Map.of("releasedBy", "checker1")));

        assertThat(saga(id).status()).isEqualTo(SagaStatus.RUNNING);
        assertThat(saga(id).step()).isEqualTo(SagaStep.CAPTURE);
        assertThat(lastCommand(id).type()).isEqualTo("CaptureHold");
        succeed(id, "HoldCaptured");
        succeed(id, "AccountCredited");
        assertThat(saga(id).status()).isEqualTo(SagaStatus.COMPLETED);
        assertThat(reportedStatuses(id)).containsExactly("FUNDS_HELD", "FRAUD_HOLD", "SCREENED", "CAPTURED",
                "CREDITED", "COMPLETED");
    }

    @Test
    void aFraudHoldRejectedByTheCheckerReleasesTheHoldAndFails() {
        String id = start();
        succeed(id, "FundsHeld");
        EventEnvelope screen = lastCommand(id);
        service.onReply(reply(screen, "ScreeningHeld"));

        service.onReply(failure(screen, "ScreeningRejected", "REJECTED_BY_CHECKER"));
        assertThat(lastCommand(id).type()).isEqualTo("ReleaseHold");
        succeed(id, "HoldReleased");

        assertThat(saga(id).status()).isEqualTo(SagaStatus.FAILED);
        assertThat(reportedStatuses(id)).containsExactly("FUNDS_HELD", "FRAUD_HOLD", "FAILED");
        assertThat(stepRows(id)).contains("SCREEN:FORWARD:FAILED", "RELEASE_HOLD:COMPENSATION:COMPLETED");
    }

    // ---- ledger contention: a NEW command id each time (the ledger would replay the stored failure otherwise)

    @Test
    void transientContentionReissuesTheStepWithANewCommandIdThenGivesUp() {
        String id = start();
        EventEnvelope first = lastCommand(id);

        for (int attempt = 1; attempt <= 4; attempt++) {
            service.onReply(failure(lastCommand(id), "HoldRejected", "CONTENTION"));
            SagaRow s = saga(id);
            assertThat(s.status()).isEqualTo(SagaStatus.RUNNING);
            assertThat(s.step()).isEqualTo(SagaStep.HOLD_FUNDS);
            assertThat(s.attempts()).isEqualTo(attempt);
            assertThat(lastCommand(id).eventId()).isNotEqualTo(first.eventId());
        }
        assertThat(commandTypes(id)).containsOnly("HoldFunds").hasSize(5);
        assertThat(commands(id).stream().map(EventEnvelope::eventId).distinct()).hasSize(5);

        // the fifth failure exhausts max-command-attempts (5): now it is a real failure
        service.onReply(failure(lastCommand(id), "HoldRejected", "CONTENTION"));
        assertThat(saga(id).status()).isEqualTo(SagaStatus.FAILED);
        assertThat(saga(id).failureReason()).isEqualTo("CONTENTION");
    }

    @Test
    void contentionDuringCompensationIsRetriedUntilItSucceeds() {
        String id = start();
        reachCredit(id);
        service.onReply(failure(lastCommand(id), "CreditFailed", "ACCOUNT_FROZEN"));
        EventEnvelope firstReverse = lastCommand(id);

        service.onReply(failure(firstReverse, "ReverseFailed", "CONTENTION"));
        assertThat(saga(id).status()).isEqualTo(SagaStatus.COMPENSATING);
        assertThat(lastCommand(id).type()).isEqualTo("ReverseCapture");
        assertThat(lastCommand(id).eventId()).isNotEqualTo(firstReverse.eventId());

        succeed(id, "CaptureReversed");
        assertThat(saga(id).status()).isEqualTo(SagaStatus.FAILED);
        assertThat(saga(id).failureReason()).isEqualTo("CREDIT_FAILED:ACCOUNT_FROZEN");
    }

    // ---- compensation that cannot be applied needs an operator

    @Test
    void aCompensationThatFailsForGoodIsFlaggedForAnOperator() {
        String id = start();
        succeed(id, "FundsHeld");
        service.onReply(failure(lastCommand(id), "ScreeningRejected", "X"));
        double before = meters.counter("saga.ended", "status", "COMPENSATION_FAILED").count();

        service.onReply(failure(lastCommand(id), "ReleaseFailed", "HOLD_CAPTURED"));

        SagaRow s = saga(id);
        assertThat(s.status()).isEqualTo(SagaStatus.COMPENSATION_FAILED);
        assertThat(s.failureReason()).contains("SCREENING_REJECTED").contains("COMPENSATION_FAILED:HOLD_CAPTURED");
        assertThat(reportedStatuses(id)).containsExactly("FUNDS_HELD", "FAILED");
        EventEnvelope failed = transferEvents(id, "TransferFailed").get(0);
        assertThat(failed.payload().get("compensationFailed").asBoolean()).isTrue();
        assertThat(meters.counter("saga.ended", "status", "COMPENSATION_FAILED").count()).isEqualTo(before + 1);
        // and the recovery sweeper leaves it alone
        jdbc.update("UPDATE sagas SET last_command_sent_at = now() - interval '1 hour' WHERE saga_id = ?",
                s.sagaId());
        assertThat(service.resendStuck()).isZero();
    }

    @Test
    void anAbandonedSagaNeverLeavesAnActiveHoldBehind() {
        // for every way a saga can fail, the commands issued end with ReleaseHold / ReverseCapture / nothing to undo
        String insufficient = start();
        service.onReply(failure(lastCommand(insufficient), "HoldRejected", "INSUFFICIENT_FUNDS"));
        String rejected = start();
        succeed(rejected, "FundsHeld");
        service.onReply(failure(lastCommand(rejected), "ScreeningRejected", "x"));
        succeed(rejected, "HoldReleased");
        assertThat(commandTypes(insufficient)).doesNotContain("CaptureHold");
        assertThat(commandTypes(rejected)).endsWith("ReleaseHold");
        assertThat(commandTypes(rejected)).doesNotContain("CaptureHold", "CreditAccount");
    }
}
