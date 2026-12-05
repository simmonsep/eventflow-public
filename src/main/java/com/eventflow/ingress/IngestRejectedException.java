package com.eventflow.ingress;

import java.time.Duration;
import org.springframework.http.HttpStatus;

/**
 * A refused ingest. Carries the HTTP status and a stable machine code, because the caller is a
 * webhook sender that will decide whether to retry based on exactly those two things.
 */
public class IngestRejectedException extends RuntimeException {

    private final HttpStatus status;
    private final String code;
    private final Duration retryAfter;

    public IngestRejectedException(HttpStatus status, String code, String message) {
        this(status, code, message, null);
    }

    public IngestRejectedException(HttpStatus status, String code, String message, Duration retryAfter) {
        super(message);
        this.status = status;
        this.code = code;
        this.retryAfter = retryAfter;
    }

    public HttpStatus status() {
        return status;
    }

    public String code() {
        return code;
    }

    public Duration retryAfter() {
        return retryAfter;
    }

    public static IngestRejectedException unauthorized(String code, String message) {
        return new IngestRejectedException(HttpStatus.UNAUTHORIZED, code, message);
    }

    public static IngestRejectedException badRequest(String code, String message) {
        return new IngestRejectedException(HttpStatus.BAD_REQUEST, code, message);
    }
}
