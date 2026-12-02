package com.guardianservices.payments.orchestrator.saga;

public enum SagaStatus {
    /** A command is outstanding (forward direction). */
    RUNNING,
    /** Waiting on a human: the fraud screen held the transfer. No command is outstanding. */
    PAUSED,
    /** A compensation command is outstanding. */
    COMPENSATING,
    COMPLETED,
    /** Ended unsuccessfully with every effect undone. */
    FAILED,
    /** A compensation could not be applied: money may be parked and needs an operator. */
    COMPENSATION_FAILED;

    public boolean isTerminal() {
        return this == COMPLETED || this == FAILED || this == COMPENSATION_FAILED;
    }
}
