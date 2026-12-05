package com.eventflow.delivery;

import java.time.Duration;

/**
 * What one HTTP attempt produced.
 *
 * <p>The classification is part of the contract, not an implementation detail: it decides whether
 * the receiver is called again automatically, and it is what the timeline shows to a user.</p>
 */
public record SendOutcome(
        Outcome outcome,
        Integer statusCode,
        String errorClass,
        String detail,
        Duration retryAfter) {

    public enum Outcome {
        /** 2xx. The receiver accepted responsibility for the event. */
        SUCCESS,
        /** Worth trying again automatically: timeout, connection error, 408, 425, 429, 5xx. */
        RETRYABLE,
        /** The receiver said no in a way that retrying will not fix: other 4xx, bad payload. */
        PERMANENT,
        /** The outbound policy refused the destination; there is no call to retry. */
        BLOCKED
    }

    public static SendOutcome success(int statusCode) {
        return new SendOutcome(Outcome.SUCCESS, statusCode, null, null, null);
    }

    public static SendOutcome retryable(Integer statusCode, String errorClass, String detail,
                                        Duration retryAfter) {
        return new SendOutcome(Outcome.RETRYABLE, statusCode, errorClass, detail, retryAfter);
    }

    public static SendOutcome permanent(int statusCode, String detail) {
        return new SendOutcome(Outcome.PERMANENT, statusCode, "HTTP_" + statusCode, detail, null);
    }

    public static SendOutcome blocked(String detail) {
        return new SendOutcome(Outcome.BLOCKED, null, "BLOCKED_DESTINATION", detail, null);
    }
}
