package com.guardianservices.payments.common.events;

/** Kafka topic names (ARCHITECTURE.md section 7.1). */
public final class Topics {

    public static final String TRANSFER_EVENTS = "payments.transfer.events";
    public static final String SAGA_COMMANDS_LEDGER = "payments.saga.commands.ledger";
    public static final String SAGA_COMMANDS_FRAUD = "payments.saga.commands.fraud";
    public static final String SAGA_REPLIES = "payments.saga.replies";
    public static final String TRANSFER_STATUS = "payments.transfer.status";
    public static final String FRAUD_HOLD_QUEUE = "payments.fraud.holdqueue";
    public static final String AUDIT = "payments.audit";
    public static final String DLQ_SUFFIX = ".dlq";

    private Topics() {
    }

    public static String dlq(String topic) {
        return topic + DLQ_SUFFIX;
    }
}
