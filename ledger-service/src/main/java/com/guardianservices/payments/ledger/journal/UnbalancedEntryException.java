package com.guardianservices.payments.ledger.journal;

/** The posting set is not a valid balanced entry. Never retryable. */
public class UnbalancedEntryException extends IllegalArgumentException {

    private static final long serialVersionUID = 1L;

    public UnbalancedEntryException(String message) {
        super(message);
    }
}
