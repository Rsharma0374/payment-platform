package com.guardianservices.payments.common.dlq;

/**
 * A dead letter as shown to OPS. {@code valuePreview} is truncated and passed through the log redaction filter;
 * {@code valid} says whether it would pass schema re-validation if replayed.
 */
public record DlqRecord(int partition, long offset, String key, long timestamp, String valuePreview,
                        String exceptionClass, String exceptionMessage, boolean valid, String validationError) {
}
