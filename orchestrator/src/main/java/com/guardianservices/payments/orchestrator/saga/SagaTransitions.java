package com.guardianservices.payments.orchestrator.saga;

import java.util.List;

/**
 * The saga state machine as a pure function (ARCHITECTURE section 5.2). Given where the saga is and which reply
 * arrived, it says what to do next; {@link SagaService} performs it. Keeping it pure makes the whole table testable
 * row by row.
 *
 * <pre>
 *  step         success reply        failure reply                         compensation
 *  HOLD_FUNDS   FundsHeld            HoldRejected                          -
 *  SCREEN       ScreeningApproved    ScreeningRejected / ScreeningHeld     ReleaseHold (held: pause, resume at CAPTURE)
 *  CAPTURE      HoldCaptured         CaptureFailed                         ReleaseHold
 *  CREDIT       AccountCredited      CreditFailed                          ReverseCapture
 * </pre>
 */
public final class SagaTransitions {

    /** The reason code the ledger uses for a transient optimistic-lock failure. */
    public static final String CONTENTION = "CONTENTION";

    public enum Outcome {
        /** Step succeeded: report statuses, issue the command for {@code next}. */
        ADVANCE,
        /** The fraud screen held the transfer: stop and wait for a human decision. */
        PAUSE,
        /** Transient failure: re-issue the same step with a new command id. */
        RETRY,
        /** Step failed: undo earlier effects by running compensation step {@code next}. */
        COMPENSATE,
        /** Nothing (more) to undo: the saga ends FAILED. {@code reason == null} means "the stored failure reason". */
        FAIL,
        /** The last step succeeded. */
        COMPLETE,
        /** A compensation itself failed for good: needs an operator. */
        COMPENSATION_FAILED,
        /** Not a reply this state expects (duplicate, late or out of order). */
        IGNORE
    }

    /**
     * @param reports TransferStatusChanged statuses to emit, in order
     * @param reason  failure reason to record (for COMPENSATE / FAIL / COMPENSATION_FAILED)
     */
    public record Transition(Outcome outcome, SagaStep next, List<String> reports, String reason) {
        static Transition of(Outcome outcome) {
            return new Transition(outcome, null, List.of(), null);
        }
    }

    private SagaTransitions() {
    }

    public static Transition decide(SagaStep step, SagaStatus status, String replyType, String reason, int attempts,
                                    int maxAttempts) {
        if (status.isTerminal()) {
            return Transition.of(Outcome.IGNORE);
        }
        boolean transientFailure = CONTENTION.equals(reason) && attempts + 1 < maxAttempts;
        String why = reason == null ? "UNKNOWN" : reason;

        return switch (step) {
            case HOLD_FUNDS -> switch (replyType) {
                case "FundsHeld" -> advance(SagaStep.SCREEN, "FUNDS_HELD");
                case "HoldRejected" -> transientFailure ? Transition.of(Outcome.RETRY) : fail(why);
                default -> Transition.of(Outcome.IGNORE);
            };
            case SCREEN -> switch (replyType) {
                // approval also resumes a PAUSED saga: processing continues at CAPTURE
                case "ScreeningApproved" -> advance(SagaStep.CAPTURE, "SCREENED");
                case "ScreeningHeld" -> status == SagaStatus.PAUSED ? Transition.of(Outcome.IGNORE)
                        : new Transition(Outcome.PAUSE, null, List.of("FRAUD_HOLD"), null);
                case "ScreeningRejected" -> compensate(SagaStep.RELEASE_HOLD, "SCREENING_REJECTED");
                default -> Transition.of(Outcome.IGNORE);
            };
            case CAPTURE -> switch (replyType) {
                case "HoldCaptured" -> advance(SagaStep.CREDIT, "CAPTURED");
                case "CaptureFailed" -> transientFailure ? Transition.of(Outcome.RETRY)
                        : compensate(SagaStep.RELEASE_HOLD, "CAPTURE_FAILED:" + why);
                default -> Transition.of(Outcome.IGNORE);
            };
            case CREDIT -> switch (replyType) {
                case "AccountCredited" -> new Transition(Outcome.COMPLETE, SagaStep.COMPLETE,
                        List.of("CREDITED", "COMPLETED"), null);
                case "CreditFailed" -> transientFailure ? Transition.of(Outcome.RETRY)
                        : compensate(SagaStep.REVERSE_CAPTURE, "CREDIT_FAILED:" + why);
                default -> Transition.of(Outcome.IGNORE);
            };
            case RELEASE_HOLD -> switch (replyType) {
                case "HoldReleased" -> new Transition(Outcome.FAIL, null, List.of("FAILED"), null);
                case "ReleaseFailed" -> transientFailure ? Transition.of(Outcome.RETRY) : compensationFailed(why);
                default -> Transition.of(Outcome.IGNORE);
            };
            case REVERSE_CAPTURE -> switch (replyType) {
                case "CaptureReversed" -> new Transition(Outcome.FAIL, null, List.of("FAILED"), null);
                case "ReverseFailed" -> transientFailure ? Transition.of(Outcome.RETRY) : compensationFailed(why);
                default -> Transition.of(Outcome.IGNORE);
            };
            case COMPLETE -> Transition.of(Outcome.IGNORE);
        };
    }

    private static Transition advance(SagaStep next, String report) {
        return new Transition(Outcome.ADVANCE, next, List.of(report), null);
    }

    /** A failure with nothing to undo: the saga ends FAILED straight away. */
    private static Transition fail(String reason) {
        return new Transition(Outcome.FAIL, null, List.of("FAILED"), reason);
    }

    private static Transition compensate(SagaStep compensation, String reason) {
        return new Transition(Outcome.COMPENSATE, compensation, List.of(), reason);
    }

    private static Transition compensationFailed(String why) {
        return new Transition(Outcome.COMPENSATION_FAILED, null, List.of("FAILED"), "COMPENSATION_FAILED:" + why);
    }
}
