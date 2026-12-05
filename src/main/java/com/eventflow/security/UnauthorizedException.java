package com.eventflow.security;

/** A request that carried no usable token. Mapped to 401 by the API advice. */
public class UnauthorizedException extends RuntimeException {

    public UnauthorizedException(String message) {
        super(message);
    }
}
