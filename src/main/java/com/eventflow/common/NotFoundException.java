package com.eventflow.common;

/**
 * A resource the caller is not allowed to know exists.
 *
 * <p>Workspace boundaries answer 404 rather than 403: "forbidden" still confirms there is something
 * there. This is thrown by services that read rows without an HTTP request in hand, and mapped to
 * 404 by the API advice.</p>
 */
public class NotFoundException extends RuntimeException {

    public NotFoundException(String message) {
        super(message);
    }
}
