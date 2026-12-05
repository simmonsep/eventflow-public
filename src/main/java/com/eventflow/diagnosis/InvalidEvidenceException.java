package com.eventflow.diagnosis;

/** At least one citation in the answer does not resolve. The run fails rather than half-publishes. */
public class InvalidEvidenceException extends RuntimeException {

    public InvalidEvidenceException(String message) {
        super(message);
    }
}
