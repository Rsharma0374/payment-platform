package com.guardianservices.payments.common.errors;

/** Business exception mapped to an RFC 9457 Problem Details response. */
public class PaymentsException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final ErrorCode code;

    public PaymentsException(ErrorCode code, String message) {
        super(message);
        this.code = code;
    }

    public ErrorCode code() {
        return code;
    }
}
