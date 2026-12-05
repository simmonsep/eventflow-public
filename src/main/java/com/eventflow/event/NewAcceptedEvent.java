package com.eventflow.event;

import java.time.Instant;
import java.util.UUID;

/** Values needed to persist one accepted event. */
public record NewAcceptedEvent(
        UUID id,
        UUID workspaceId,
        UUID sourceId,
        String idempotencyKey,
        String payloadDigest,
        String eventType,
        String eventVersion,
        Instant occurredAt,
        Instant receivedAt,
        String correlationId,
        String rawPayload,
        int payloadBytes) {
}
