package com.eventflow.ingress;

import java.time.Instant;
import java.util.UUID;

/** Wire form of {@link IngestResult}. */
public record IngestResponse(
        UUID eventId,
        IngestStatus status,
        Instant receivedAt,
        UUID duplicateOf,
        String code,
        String message) {

    public static IngestResponse from(IngestResult result) {
        return new IngestResponse(result.eventId(), result.status(), result.receivedAt(),
                result.duplicateOf(), result.code(), result.message());
    }
}
