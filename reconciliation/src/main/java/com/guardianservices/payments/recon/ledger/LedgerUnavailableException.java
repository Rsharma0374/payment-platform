package com.guardianservices.payments.recon.ledger;

/**
 * The ledger (or the UAM login it needs) could not be reached or refused the request. The run fails.
 * {@link #isRetryable()} separates a transient failure (5xx, 429, network) from one a retry cannot fix (403, 404,
 * bad credentials, malformed data).
 */
public class LedgerUnavailableException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final boolean retryable;

    public LedgerUnavailableException(String message) {
        this(message, null, false);
    }

    public LedgerUnavailableException(String message, Throwable cause) {
        this(message, cause, false);
    }

    private LedgerUnavailableException(String message, Throwable cause, boolean retryable) {
        super(message, cause);
        this.retryable = retryable;
    }

    public static LedgerUnavailableException transientFailure(String message, Throwable cause) {
        return new LedgerUnavailableException(message, cause, true);
    }

    public boolean isRetryable() {
        return retryable;
    }
}
