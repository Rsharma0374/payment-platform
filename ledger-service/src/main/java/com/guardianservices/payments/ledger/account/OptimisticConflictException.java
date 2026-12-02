package com.guardianservices.payments.ledger.account;

/** The account row changed between read and write (version mismatch). Callers retry. */
public class OptimisticConflictException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public OptimisticConflictException(String message) {
        super(message);
    }
}
