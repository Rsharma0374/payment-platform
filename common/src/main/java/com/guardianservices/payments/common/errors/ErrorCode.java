package com.guardianservices.payments.common.errors;

import org.springframework.http.HttpStatus;

/** Stable machine-readable error codes returned as the {@code code} member of Problem Details. */
public enum ErrorCode {
    VALIDATION_FAILED(HttpStatus.BAD_REQUEST),
    UNAUTHENTICATED(HttpStatus.UNAUTHORIZED),
    FORBIDDEN(HttpStatus.FORBIDDEN),
    NOT_FOUND(HttpStatus.NOT_FOUND),
    METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED),
    UNSUPPORTED_MEDIA_TYPE(HttpStatus.UNSUPPORTED_MEDIA_TYPE),
    CONFLICT(HttpStatus.CONFLICT),
    REQUEST_IN_PROGRESS(HttpStatus.CONFLICT),
    IDEMPOTENCY_KEY_REUSED(HttpStatus.UNPROCESSABLE_ENTITY),
    IDEMPOTENCY_KEY_REQUIRED(HttpStatus.BAD_REQUEST),
    INSUFFICIENT_FUNDS(HttpStatus.UNPROCESSABLE_ENTITY),
    ACCOUNT_FROZEN(HttpStatus.UNPROCESSABLE_ENTITY),
    MAKER_CHECKER_VIOLATION(HttpStatus.FORBIDDEN),
    INVALID_STATE(HttpStatus.CONFLICT),
    /** The request body exceeds {@code payments.http.max-body-bytes} (SECURITY A4: 64 KB). */
    PAYLOAD_TOO_LARGE(HttpStatus.PAYLOAD_TOO_LARGE),
    /** A reconciliation run could not complete (missing/invalid settlement file, ledger unreachable). */
    RECON_FAILED(HttpStatus.UNPROCESSABLE_ENTITY),
    /** A dependency (database, cache) was too slow or unreachable within its time budget. Retry shortly. */
    SERVICE_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE),
    /** A bulkhead is full: the service is shedding load instead of queueing. Retry shortly. */
    OVERLOADED(HttpStatus.SERVICE_UNAVAILABLE),
    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR);

    private final HttpStatus status;

    ErrorCode(HttpStatus status) {
        this.status = status;
    }

    public HttpStatus status() {
        return status;
    }
}
