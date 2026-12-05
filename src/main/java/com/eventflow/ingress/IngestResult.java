package com.eventflow.ingress;

import java.time.Instant;
import java.util.UUID;

/**
 * What the caller is told. {@code duplicateOf} is set only for {@link IngestStatus#DUPLICATE}: the
 * sender needs the original id to reconcile, not a fresh one for an event that already exists.
 */
public record IngestResult(
        UUID eventId,
        IngestStatus status,
        Instant receivedAt,
        UUID duplicateOf,
        String code,
        String message) {

    public static IngestResult accepted(UUID eventId, Instant receivedAt) {
        return new IngestResult(eventId, IngestStatus.ACCEPTED, receivedAt, null,
                "accepted", "Event and outbox record committed");
    }

    public static IngestResult duplicate(UUID eventId, Instant receivedAt) {
        return new IngestResult(eventId, IngestStatus.DUPLICATE, receivedAt, eventId,
                "duplicate", "Same idempotency key and payload digest; original event returned");
    }
}
