package com.eventflow.delivery;

import java.time.Instant;
import java.util.UUID;

/**
 * A delivery the worker has just claimed, with everything needed to make the HTTP call.
 *
 * <p>The payload is read in the same statement that takes the lease, so the body that is sent is the
 * body that was stored, not one fetched later from a row that may have moved on.</p>
 */
public record DeliveryRecord(
        UUID id,
        UUID workspaceId,
        UUID eventId,
        UUID targetId,
        UUID routeDecisionId,
        String eventType,
        String payloadJson,
        int attempts,
        int attemptRound,
        int leaseVersion,
        Instant createdAt) {
}
