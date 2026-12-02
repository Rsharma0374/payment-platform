package com.guardianservices.payments.orchestrator.saga;

import static org.assertj.core.api.Assertions.assertThat;

import com.guardianservices.payments.common.events.EventEnvelope;
import com.guardianservices.payments.common.events.Topics;
import com.guardianservices.payments.orchestrator.support.SagaIntegrationTest;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class SagaHappyPathIT extends SagaIntegrationTest {

    @Autowired MeterRegistry meters;

    @Test
    void transferAcceptedStartsASagaAndSendsHoldFundsToTheLedger() {
        String id = newTransferId();
        EventEnvelope accepted = accepted(id, 250_000, "ENFORCE");

        service.start(accepted);

        SagaRow saga = saga(id);
        assertThat(saga.step()).isEqualTo(SagaStep.HOLD_FUNDS);
        assertThat(saga.status()).isEqualTo(SagaStatus.RUNNING);
        assertThat(saga.lastCommandId()).isNotNull();
        assertThat(saga.lastCommandSentAt()).isNotNull();
        assertThat(saga.correlationId()).isEqualTo(accepted.correlationId());

        List<EventEnvelope> out = outbox(id, Topics.SAGA_COMMANDS_LEDGER);
        assertThat(out).hasSize(1);
        EventEnvelope hold = out.get(0);
        assertThat(hold.type()).isEqualTo("HoldFunds");
        assertThat(hold.eventId()).isEqualTo(saga.lastCommandId());            // commandId == envelope id
        assertThat(hold.sagaId()).isEqualTo(saga.sagaId().toString());
        assertThat(hold.transferId()).isEqualTo(id);
        assertThat(hold.correlationId()).isEqualTo(accepted.correlationId());
        assertThat(hold.causationId()).isEqualTo(accepted.eventId().toString());
        assertThat(hold.producer()).isEqualTo("orchestrator");
        assertThat(hold.occurredAt()).isNotNull();                            // issuedAt
        assertThat(hold.payload().get("accountId").asText()).isEqualTo("ACC-1001");
        assertThat(hold.payload().get("amountMinor").asLong()).isEqualTo(250_000);
        assertThat(hold.payload().get("currency").asText()).isEqualTo("INR");
        assertThat(hold.payload().get("ownerRef").asText()).isEqualTo("maker1");   // ADR-0013: ledger checks ownership
    }

    @Test
    void opsInitiatedTransfersDoNotAskTheLedgerToCheckOwnership() {
        String id = newTransferId();
        service.start(accepted(id, 100, "SKIP"));
        assertThat(lastCommand(id).payload().has("ownerRef")).isFalse();
    }

    @Test
    void theSagaWalksHoldScreenCaptureCreditComplete() {
        String id = start();
        double heldBefore = meters.find("saga.step.duration").tag("step", "HOLD_FUNDS").timers().stream()
                .mapToLong(t -> t.count()).sum();

        succeed(id, "FundsHeld");
        assertThat(saga(id).step()).isEqualTo(SagaStep.SCREEN);
        EventEnvelope screen = lastCommand(id);
        assertThat(screen.type()).isEqualTo("ScreenTransfer");
        assertThat(outbox(id, Topics.SAGA_COMMANDS_FRAUD)).hasSize(1);          // fraud commands go to the fraud topic
        assertThat(screen.payload().get("debtorAccount").asText()).isEqualTo("ACC-1001");
        assertThat(screen.payload().get("creditorAccount").asText()).isEqualTo("ACC-1002");
        assertThat(screen.payload().get("amountMinor").asLong()).isEqualTo(250_000);
        assertThat(screen.payload().get("makerUserId").asText()).isEqualTo("maker1");

        succeed(id, "ScreeningApproved");
        assertThat(saga(id).step()).isEqualTo(SagaStep.CAPTURE);
        assertThat(lastCommand(id).type()).isEqualTo("CaptureHold");

        succeed(id, "HoldCaptured");
        assertThat(saga(id).step()).isEqualTo(SagaStep.CREDIT);
        EventEnvelope credit = lastCommand(id);
        assertThat(credit.type()).isEqualTo("CreditAccount");
        assertThat(credit.payload().get("accountId").asText()).isEqualTo("ACC-1002");   // the creditor
        assertThat(credit.payload().get("amountMinor").asLong()).isEqualTo(250_000);

        succeed(id, "AccountCredited");
        // the payment's reference travels on the commands that post journal entries, for reconciliation
        String e2e = "E2E-" + id.substring(0, 8);
        assertThat(commands(id).stream().filter(c -> c.type().equals("CaptureHold")).findFirst().get().payload()
                .get("endToEndId").asText()).isEqualTo(e2e);
        assertThat(credit.payload().get("endToEndId").asText()).isEqualTo(e2e);
        assertThat(commands(id).get(0).payload().has("endToEndId")).isFalse();         // HoldFunds posts no entry
        SagaRow done = saga(id);
        assertThat(done.status()).isEqualTo(SagaStatus.COMPLETED);
        assertThat(commandTypes(id)).containsExactly("HoldFunds", "ScreenTransfer", "CaptureHold", "CreditAccount");

        // payment-api sees every state, in order, and the lifecycle events are published
        assertThat(reportedStatuses(id)).containsExactly("FUNDS_HELD", "SCREENED", "CAPTURED", "CREDITED", "COMPLETED");
        assertThat(transferEvents(id, "TransferCompleted")).hasSize(1);
        assertThat(transferEvents(id, "TransferFailed")).isEmpty();
        assertThat(transferEvents(id, "TransferCompleted").get(0).sagaId()).isEqualTo(done.sagaId().toString());

        // audit trail: one step row per command, all completed
        assertThat(jdbc.queryForList("SELECT step || ':' || direction || ':' || status FROM saga_steps "
                + "WHERE saga_id = ? ORDER BY id", String.class, done.sagaId())).containsExactly(
                "HOLD_FUNDS:FORWARD:COMPLETED", "SCREEN:FORWARD:COMPLETED", "CAPTURE:FORWARD:COMPLETED",
                "CREDIT:FORWARD:COMPLETED");
        assertThat(meters.find("saga.step.duration").tag("step", "HOLD_FUNDS").timers().stream()
                .mapToLong(t -> t.count()).sum()).isGreaterThan((long) heldBefore);
        assertThat(meters.find("saga.ended").tag("status", "COMPLETED").counter()).isNotNull();
    }

    @Test
    void sagaActiveGaugeCountsOnlyUnfinishedSagas() {
        double before = meters.get("saga.active").gauge().value();
        String id = start();
        assertThat(meters.get("saga.active").gauge().value()).isEqualTo(before + 1);
        reachCredit(id);
        succeed(id, "AccountCredited");
        assertThat(meters.get("saga.active").gauge().value()).isEqualTo(before);
    }

    @Test
    void everyStateChangeAndItsOutboundMessageCommitTogether() {
        String id = start();
        long outboxBefore = jdbc.queryForObject("SELECT count(*) FROM outbox WHERE key = ?", Long.class, id);
        EventEnvelope hold = lastCommand(id);
        EventEnvelope bad = reply(hold, "FundsHeld");
        // make the transaction fail after the saga row was updated but before it commits
        com.guardianservices.payments.orchestrator.support.TestDatabase.ownerJdbc().execute("ALTER TABLE outbox ADD CONSTRAINT outbox_block_screen CHECK (topic <> 'payments.saga.commands.fraud') NOT VALID");
        try {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.onReply(bad)).isInstanceOf(Exception.class);
        } finally {
            com.guardianservices.payments.orchestrator.support.TestDatabase.ownerJdbc().execute("ALTER TABLE outbox DROP CONSTRAINT outbox_block_screen");
        }
        // nothing leaked: still waiting at HOLD_FUNDS, the reply was not recorded as processed, no stray outbox rows
        assertThat(saga(id).step()).isEqualTo(SagaStep.HOLD_FUNDS);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE key = ?", Long.class, id))
                .isEqualTo(outboxBefore);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM processed_replies WHERE event_id = ?",
                Long.class, bad.eventId())).isZero();
        // and the same reply succeeds once the fault is gone (it is not "used up")
        service.onReply(bad);
        assertThat(saga(id).step()).isEqualTo(SagaStep.SCREEN);
    }
}
