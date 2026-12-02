package com.guardianservices.payments.orchestrator.saga;

import static com.guardianservices.payments.orchestrator.saga.SagaStatus.COMPENSATING;
import static com.guardianservices.payments.orchestrator.saga.SagaStatus.COMPLETED;
import static com.guardianservices.payments.orchestrator.saga.SagaStatus.FAILED;
import static com.guardianservices.payments.orchestrator.saga.SagaStatus.PAUSED;
import static com.guardianservices.payments.orchestrator.saga.SagaStatus.RUNNING;
import static com.guardianservices.payments.orchestrator.saga.SagaStep.CAPTURE;
import static com.guardianservices.payments.orchestrator.saga.SagaStep.CREDIT;
import static com.guardianservices.payments.orchestrator.saga.SagaStep.HOLD_FUNDS;
import static com.guardianservices.payments.orchestrator.saga.SagaStep.RELEASE_HOLD;
import static com.guardianservices.payments.orchestrator.saga.SagaStep.REVERSE_CAPTURE;
import static com.guardianservices.payments.orchestrator.saga.SagaStep.SCREEN;
import static com.guardianservices.payments.orchestrator.saga.SagaTransitions.Outcome.ADVANCE;
import static com.guardianservices.payments.orchestrator.saga.SagaTransitions.Outcome.COMPENSATE;
import static com.guardianservices.payments.orchestrator.saga.SagaTransitions.Outcome.COMPENSATION_FAILED;
import static com.guardianservices.payments.orchestrator.saga.SagaTransitions.Outcome.COMPLETE;
import static com.guardianservices.payments.orchestrator.saga.SagaTransitions.Outcome.FAIL;
import static com.guardianservices.payments.orchestrator.saga.SagaTransitions.Outcome.IGNORE;
import static com.guardianservices.payments.orchestrator.saga.SagaTransitions.Outcome.PAUSE;
import static com.guardianservices.payments.orchestrator.saga.SagaTransitions.Outcome.RETRY;
import static org.assertj.core.api.Assertions.assertThat;

import com.guardianservices.payments.orchestrator.saga.SagaTransitions.Outcome;
import com.guardianservices.payments.orchestrator.saga.SagaTransitions.Transition;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** Every row of the ARCHITECTURE.md section 5.2 table, plus the recovery rules around it. */
class SagaTransitionsTest {

    private static final int MAX = 5;

    private static Arguments row(SagaStep step, SagaStatus status, String reply, String reason, Outcome outcome,
                                 SagaStep next, List<String> reports) {
        return Arguments.of(step, status, reply, reason, outcome, next, reports);
    }

    static Stream<Arguments> table() {
        return Stream.of(
                // 1 HOLD_FUNDS: nothing to undo on failure
                row(HOLD_FUNDS, RUNNING, "FundsHeld", null, ADVANCE, SCREEN, List.of("FUNDS_HELD")),
                row(HOLD_FUNDS, RUNNING, "HoldRejected", "INSUFFICIENT_FUNDS", FAIL, null, List.of("FAILED")),
                row(HOLD_FUNDS, RUNNING, "HoldRejected", "ACCOUNT_FROZEN", FAIL, null, List.of("FAILED")),
                // 2 SCREEN: reject -> ReleaseHold; hold -> pause; approval (also after a hold) -> CAPTURE
                row(SCREEN, RUNNING, "ScreeningApproved", null, ADVANCE, CAPTURE, List.of("SCREENED")),
                row(SCREEN, RUNNING, "ScreeningRejected", "SANCTIONS", COMPENSATE, RELEASE_HOLD, List.of()),
                row(SCREEN, RUNNING, "ScreeningHeld", null, PAUSE, null, List.of("FRAUD_HOLD")),
                row(SCREEN, PAUSED, "ScreeningApproved", null, ADVANCE, CAPTURE, List.of("SCREENED")),
                row(SCREEN, PAUSED, "ScreeningRejected", null, COMPENSATE, RELEASE_HOLD, List.of()),
                row(SCREEN, PAUSED, "ScreeningHeld", null, IGNORE, null, List.of()),
                // 3 CAPTURE: failure -> ReleaseHold
                row(CAPTURE, RUNNING, "HoldCaptured", null, ADVANCE, CREDIT, List.of("CAPTURED")),
                row(CAPTURE, RUNNING, "CaptureFailed", "HOLD_NOT_ACTIVE", COMPENSATE, RELEASE_HOLD, List.of()),
                // 4 CREDIT: failure -> ReverseCapture
                row(CREDIT, RUNNING, "AccountCredited", null, COMPLETE, SagaStep.COMPLETE,
                        List.of("CREDITED", "COMPLETED")),
                row(CREDIT, RUNNING, "CreditFailed", "ACCOUNT_NOT_FOUND", COMPENSATE, REVERSE_CAPTURE, List.of()),
                // compensations end the saga FAILED, or need an operator
                row(RELEASE_HOLD, COMPENSATING, "HoldReleased", null, FAIL, null, List.of("FAILED")),
                row(RELEASE_HOLD, COMPENSATING, "ReleaseFailed", "HOLD_CAPTURED", COMPENSATION_FAILED, null,
                        List.of("FAILED")),
                row(REVERSE_CAPTURE, COMPENSATING, "CaptureReversed", null, FAIL, null, List.of("FAILED")),
                row(REVERSE_CAPTURE, COMPENSATING, "ReverseFailed", "CREDIT_POSTED", COMPENSATION_FAILED, null,
                        List.of("FAILED")));
    }

    @ParameterizedTest(name = "{0} / {1} / {2} -> {4}")
    @MethodSource("table")
    void everyRowOfTheSagaTable(SagaStep step, SagaStatus status, String reply, String reason, Outcome outcome,
                                SagaStep next, List<String> reports) {
        Transition t = SagaTransitions.decide(step, status, reply, reason, 0, MAX);
        assertThat(t.outcome()).isEqualTo(outcome);
        assertThat(t.next()).isEqualTo(next);
        assertThat(t.reports()).isEqualTo(reports);
    }

    @Test
    void failuresRecordWhyAndCompensationsCarryTheOriginalReason() {
        assertThat(SagaTransitions.decide(HOLD_FUNDS, RUNNING, "HoldRejected", "INSUFFICIENT_FUNDS", 0, MAX).reason())
                .isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(SagaTransitions.decide(SCREEN, RUNNING, "ScreeningRejected", "x", 0, MAX).reason())
                .isEqualTo("SCREENING_REJECTED");
        assertThat(SagaTransitions.decide(CAPTURE, RUNNING, "CaptureFailed", "HOLD_NOT_FOUND", 0, MAX).reason())
                .isEqualTo("CAPTURE_FAILED:HOLD_NOT_FOUND");
        assertThat(SagaTransitions.decide(CREDIT, RUNNING, "CreditFailed", "ACCOUNT_FROZEN", 0, MAX).reason())
                .isEqualTo("CREDIT_FAILED:ACCOUNT_FROZEN");
        // a completed compensation keeps the stored reason (null here)
        assertThat(SagaTransitions.decide(RELEASE_HOLD, COMPENSATING, "HoldReleased", null, 0, MAX).reason()).isNull();
    }

    @Test
    void transientContentionIsRetriedForEveryStepUntilAttemptsRunOut() {
        Object[][] cases = {{HOLD_FUNDS, RUNNING, "HoldRejected"}, {CAPTURE, RUNNING, "CaptureFailed"},
                {CREDIT, RUNNING, "CreditFailed"}, {RELEASE_HOLD, COMPENSATING, "ReleaseFailed"},
                {REVERSE_CAPTURE, COMPENSATING, "ReverseFailed"}};
        for (Object[] c : cases) {
            SagaStep step = (SagaStep) c[0];
            SagaStatus status = (SagaStatus) c[1];
            String reply = (String) c[2];
            assertThat(SagaTransitions.decide(step, status, reply, "CONTENTION", 0, MAX).outcome())
                    .as("%s attempt 1", step).isEqualTo(RETRY);
            assertThat(SagaTransitions.decide(step, status, reply, "CONTENTION", MAX - 2, MAX).outcome())
                    .as("%s last allowed retry", step).isEqualTo(RETRY);
            assertThat(SagaTransitions.decide(step, status, reply, "CONTENTION", MAX - 1, MAX).outcome())
                    .as("%s exhausted", step).isNotEqualTo(RETRY);
        }
        // a non-transient reason is never retried, however few attempts were made
        assertThat(SagaTransitions.decide(HOLD_FUNDS, RUNNING, "HoldRejected", "INSUFFICIENT_FUNDS", 0, MAX)
                .outcome()).isEqualTo(FAIL);
    }

    @Test
    void anExhaustedContentionFailureTakesTheNormalFailurePath() {
        assertThat(SagaTransitions.decide(HOLD_FUNDS, RUNNING, "HoldRejected", "CONTENTION", MAX - 1, MAX).outcome())
                .isEqualTo(FAIL);
        assertThat(SagaTransitions.decide(CAPTURE, RUNNING, "CaptureFailed", "CONTENTION", MAX - 1, MAX).outcome())
                .isEqualTo(COMPENSATE);
        assertThat(SagaTransitions.decide(RELEASE_HOLD, COMPENSATING, "ReleaseFailed", "CONTENTION", MAX - 1, MAX)
                .outcome()).isEqualTo(COMPENSATION_FAILED);
    }

    @Test
    void repliesThatDoNotBelongToTheCurrentStepAreIgnored() {
        assertThat(SagaTransitions.decide(SCREEN, RUNNING, "FundsHeld", null, 0, MAX).outcome()).isEqualTo(IGNORE);
        assertThat(SagaTransitions.decide(CAPTURE, RUNNING, "AccountCredited", null, 0, MAX).outcome())
                .isEqualTo(IGNORE);
        assertThat(SagaTransitions.decide(CREDIT, RUNNING, "HoldCaptured", null, 0, MAX).outcome()).isEqualTo(IGNORE);
        assertThat(SagaTransitions.decide(RELEASE_HOLD, COMPENSATING, "CaptureReversed", null, 0, MAX).outcome())
                .isEqualTo(IGNORE);
        assertThat(SagaTransitions.decide(HOLD_FUNDS, RUNNING, "Nonsense", null, 0, MAX).outcome()).isEqualTo(IGNORE);
        assertThat(SagaTransitions.decide(SagaStep.COMPLETE, RUNNING, "FundsHeld", null, 0, MAX).outcome())
                .isEqualTo(IGNORE);
    }

    @Test
    void nothingMovesOnceTheSagaIsTerminal() {
        for (SagaStatus done : new SagaStatus[] {COMPLETED, FAILED, SagaStatus.COMPENSATION_FAILED}) {
            assertThat(SagaTransitions.decide(HOLD_FUNDS, done, "FundsHeld", null, 0, MAX).outcome())
                    .isEqualTo(IGNORE);
            assertThat(SagaTransitions.decide(RELEASE_HOLD, done, "HoldReleased", null, 0, MAX).outcome())
                    .isEqualTo(IGNORE);
        }
    }

    @Test
    void everyForwardStepOfTheTableHasACompensationOrNothingToUndo() {
        // HOLD_FUNDS fails with nothing to undo; the later steps compensate as the table says
        assertThat(SagaStep.RELEASE_HOLD.isCompensation()).isTrue();
        assertThat(SagaStep.REVERSE_CAPTURE.isCompensation()).isTrue();
        assertThat(List.of(HOLD_FUNDS, SCREEN, CAPTURE, CREDIT)).noneMatch(SagaStep::isCompensation);
        assertThat(SagaStep.HOLD_FUNDS.commandType()).isEqualTo("HoldFunds");
        assertThat(SagaStep.SCREEN.topic()).isEqualTo("payments.saga.commands.fraud");
        assertThat(SagaStep.CAPTURE.topic()).isEqualTo("payments.saga.commands.ledger");
        assertThat(SagaStep.COMPLETE.commandType()).isNull();
    }
}
