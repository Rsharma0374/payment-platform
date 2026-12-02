package com.guardianservices.payments.api.idempotency;

/** A previously returned response, replayed byte-for-byte for the same key and request. */
public record StoredResponse(int status, String body) {
}
