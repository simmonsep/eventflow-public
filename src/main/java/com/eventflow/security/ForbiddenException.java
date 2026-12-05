package com.eventflow.security;

/** An authenticated caller without the role the operation needs. Mapped to 403. */
public class ForbiddenException extends RuntimeException {

    public ForbiddenException(String message) {
        super(message);
    }
}
