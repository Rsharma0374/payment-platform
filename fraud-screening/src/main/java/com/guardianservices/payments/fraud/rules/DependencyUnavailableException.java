package com.guardianservices.payments.fraud.rules;

/**
 * A rule input (Streams state, Redis) is temporarily unavailable. The command is not answered with a guess: it is
 * retried, then dead-lettered, and the orchestrator's sweeper re-issues it (fail closed, never a silent approve).
 */
public class DependencyUnavailableException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public DependencyUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }

    public DependencyUnavailableException(String message) {
        super(message);
    }
}
