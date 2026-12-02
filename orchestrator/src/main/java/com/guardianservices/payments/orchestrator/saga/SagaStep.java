package com.guardianservices.payments.orchestrator.saga;

import com.guardianservices.payments.common.events.Topics;

/** The saga steps of ARCHITECTURE section 5.2 plus their compensations. */
public enum SagaStep {
    HOLD_FUNDS("HoldFunds", Topics.SAGA_COMMANDS_LEDGER, false),
    SCREEN("ScreenTransfer", Topics.SAGA_COMMANDS_FRAUD, false),
    CAPTURE("CaptureHold", Topics.SAGA_COMMANDS_LEDGER, false),
    CREDIT("CreditAccount", Topics.SAGA_COMMANDS_LEDGER, false),
    COMPLETE(null, null, false),
    RELEASE_HOLD("ReleaseHold", Topics.SAGA_COMMANDS_LEDGER, true),
    REVERSE_CAPTURE("ReverseCapture", Topics.SAGA_COMMANDS_LEDGER, true);

    private final String commandType;
    private final String topic;
    private final boolean compensation;

    SagaStep(String commandType, String topic, boolean compensation) {
        this.commandType = commandType;
        this.topic = topic;
        this.compensation = compensation;
    }

    public String commandType() {
        return commandType;
    }

    public String topic() {
        return topic;
    }

    public boolean isCompensation() {
        return compensation;
    }
}
