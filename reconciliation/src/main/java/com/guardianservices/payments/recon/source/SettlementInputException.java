package com.guardianservices.payments.recon.source;

/** The settlement file is missing, oversized, tampered with or malformed. The run fails; nothing is guessed. */
public class SettlementInputException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public SettlementInputException(String message) {
        super(message);
    }

    public SettlementInputException(String message, Throwable cause) {
        super(message, cause);
    }
}
