package com.eventflow.outbox;

import com.eventflow.config.EventFlowProperties;
import com.eventflow.observability.IngestMetrics;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Moves committed outbox rows to Kafka.
 *
 * <p>The three rules the design asks for are visible in {@link #relayOnce()}: the claim is a short
 * transaction on its own, the network call happens outside any transaction, and the row is only
 * marked published after the broker acknowledged it. A crash between the last two steps leaves the
 * row PENDING, so the record is published again — at-least-once, which is why the aggregate id is
 * the partition key and the consumer dedupes on it.</p>
 *
 * <p>Polling PostgreSQL is the Phase A choice on purpose. CDC replaces the poll only if the measured
 * lag of the poll becomes the bottleneck.</p>
 */
@Component
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    private final OutboxRepository outbox;
    private final EventPublisher publisher;
    private final EventFlowProperties properties;
    private final IngestMetrics metrics;
    private final Clock clock;
    /** Unique per instance: two relays of the same deployment must be distinguishable in the lease. */
    private final String leaseOwner = "relay-" + UUID.randomUUID().toString().substring(0, 8);

    public OutboxRelay(OutboxRepository outbox,
                       EventPublisher publisher,
                       EventFlowProperties properties,
                       IngestMetrics metrics,
                       Clock clock) {
        this.outbox = outbox;
        this.publisher = publisher;
        this.properties = properties;
        this.metrics = metrics;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${eventflow.outbox.poll-interval:300ms}")
    public void poll() {
        if (!relayEnabled()) {
            return;
        }
        try {
            RelayOutcome outcome = relayOnce();
            if (outcome.claimed() > 0) {
                log.debug("Relay cycle {}", outcome);
            }
        } catch (RuntimeException e) {
            // A failed cycle must not kill the scheduler; the rows are still PENDING and the next
            // cycle will claim them again.
            log.warn("Relay cycle failed", e);
        }
    }

    /**
     * One claim-publish-mark cycle. Public so tests can drive it deterministically instead of
     * waiting for the scheduler.
     */
    public RelayOutcome relayOnce() {
        // No relay-enabled guard here on purpose: the flag gates the scheduler, not an explicit
        // drain. Tests and an operator draining the backlog by hand both call this directly, and
        // they must not have to flip a flag that also starts a background loop.
        EventFlowProperties.Outbox config = properties.outbox();
        List<OutboxRecord> claimed = outbox.claim(config.batchSize(), leaseOwner, config.leaseDuration());

        int published = 0;
        int deferred = 0;
        for (OutboxRecord record : claimed) {
            try {
                publisher.publish(record, config.publishTimeout());
                if (outbox.markPublished(record.id(), record.leaseVersion())) {
                    published++;
                    metrics.outboxPublished();
                } else {
                    // The lease expired while the broker was slow and another relay has already
                    // claimed the row. Its outcome wins; ours would be a stale write.
                    log.warn("Lease for outbox {} moved during publish; leaving the outcome to its current owner",
                            record.id());
                }
            } catch (Exception failure) {
                deferred++;
                defer(record, failure, config);
            }
        }
        return new RelayOutcome(claimed.size(), published, deferred);
    }

    public String leaseOwner() {
        return leaseOwner;
    }

    private void defer(OutboxRecord record, Exception failure, EventFlowProperties.Outbox config) {
        int attempts = record.attempts() + 1;
        String error = describe(failure);
        if (attempts >= config.maxAttempts()) {
            if (outbox.markFailed(record.id(), record.leaseVersion(), error)) {
                metrics.outboxExhausted();
                log.error("Outbox {} parked after {} attempts: {}", record.id(), attempts, error);
            } else {
                log.warn("Lease for outbox {} moved before it could be parked", record.id());
            }
            return;
        }
        Instant nextAttempt = clock.instant().plus(backoff(attempts, config));
        if (outbox.reschedule(record.id(), record.leaseVersion(), nextAttempt, error)) {
            metrics.outboxDeferred();
            log.warn("Outbox {} attempt {} failed ({}), retrying at {}", record.id(), attempts, error, nextAttempt);
        } else {
            log.warn("Lease for outbox {} moved before the retry could be scheduled", record.id());
        }
    }

    /** Exponential with jitter, capped: a broker outage must not turn into a synchronised retry storm. */
    Duration backoff(int attempt, EventFlowProperties.Outbox config) {
        long base = Math.max(1, config.backoffBase().toMillis());
        long cap = Math.max(base, config.backoffMax().toMillis());
        long exponential = base * (1L << Math.min(attempt - 1, 20));
        long bounded = Math.min(exponential, cap);
        double jitter = bounded * 0.2 * (ThreadLocalRandom.current().nextDouble() * 2 - 1);
        return Duration.ofMillis(Math.max(50, Math.round(bounded + jitter)));
    }

    private boolean relayEnabled() {
        return properties.outbox() != null && properties.outbox().relayEnabled();
    }

    private static String describe(Exception failure) {
        String message = failure.getMessage();
        String detail = message == null ? failure.getClass().getSimpleName()
                : failure.getClass().getSimpleName() + ": " + message;
        return detail.length() <= 500 ? detail : detail.substring(0, 500);
    }

    /** What one cycle did, returned for tests and logged at debug level. */
    public record RelayOutcome(int claimed, int published, int deferred) {
    }
}
