package com.eventflow.outbox;

import java.util.UUID;

/**
 * A claimed outbox row. {@code leaseVersion} is the value the claim produced: every write-back
 * must present it, so a relay that lost its lease cannot mark somebody else's attempt as published.
 */
public record OutboxRecord(
        UUID id,
        UUID aggregateId,
        String topic,
        String partitionKey,
        String payload,
        int attempts,
        int leaseVersion) {
}
