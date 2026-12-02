package com.guardianservices.payments.common.security;

import java.io.IOException;

/** Thrown while reading a request body that has grown past the configured limit. */
public class BodyTooLargeException extends IOException {

    private static final long serialVersionUID = 1L;

    public BodyTooLargeException(long limit) {
        super("Request body exceeds " + limit + " bytes");
    }
}
