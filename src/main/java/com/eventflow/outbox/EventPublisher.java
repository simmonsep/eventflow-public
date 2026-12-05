package com.eventflow.outbox;

import java.time.Duration;

/**
 * Publishes one claimed record. Implementations must not return until the broker acknowledged the
 * write, because returning early is exactly the bug the outbox exists to prevent.
 */
public interface EventPublisher {

    void publish(OutboxRecord record, Duration timeout) throws Exception;
}
