package com.eventflow.observability;

import com.eventflow.outbox.OutboxRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.time.Instant;
import org.springframework.stereotype.Component;

/**
 * The counters an operator actually pages on.
 *
 * <p>Ingest outcomes are counted separately (accepted / duplicate / conflict / rejected-by-code)
 * because a rising duplicate rate and a rising conflict rate mean very different things: the first
 * is a sender retrying, the second is a sender reusing a key for different content.</p>
 */
@Component
public class IngestMetrics {

    private final Counter accepted;
    private final Counter duplicate;
    private final Counter conflict;
    private final Counter published;
    private final Counter deferred;
    private final Counter exhausted;
    private final Counter deliverySucceeded;
    private final Counter deliveryFailed;
    private final Counter deliveryRetried;
    private final Timer ingestTimer;
    private final MeterRegistry registry;

    public IngestMetrics(MeterRegistry registry, OutboxRepository outbox) {
        this.registry = registry;
        this.accepted = Counter.builder("eventflow.ingress.accepted")
                .description("Requests that committed an event and an outbox record").register(registry);
        this.duplicate = Counter.builder("eventflow.ingress.duplicate")
                .description("Requests answered with the original event id").register(registry);
        this.conflict = Counter.builder("eventflow.ingress.conflict")
                .description("Idempotency key reused with a different payload digest").register(registry);
        this.published = Counter.builder("eventflow.outbox.published")
                .description("Outbox records acknowledged by the broker and marked published").register(registry);
        this.deferred = Counter.builder("eventflow.outbox.deferred")
                .description("Publish attempts deferred to a later retry").register(registry);
        this.exhausted = Counter.builder("eventflow.outbox.exhausted")
                .description("Outbox records parked after exhausting their attempts").register(registry);
        this.deliverySucceeded = Counter.builder("eventflow.delivery.succeeded")
                .description("Deliveries the receiver accepted with 2xx").register(registry);
        this.deliveryFailed = Counter.builder("eventflow.delivery.failed")
                .description("Deliveries in a terminal failed state").register(registry);
        this.deliveryRetried = Counter.builder("eventflow.delivery.retried")
                .description("Deliveries deferred to a later attempt").register(registry);
        this.ingestTimer = Timer.builder("eventflow.ingress.duration")
                .description("Time spent inside accept(), including the commit").register(registry);

        Gauge.builder("eventflow.outbox.pending", outbox, OutboxRepository::countPending)
                .description("Outbox records still waiting for the broker").register(registry);
        Gauge.builder("eventflow.outbox.oldest.pending.seconds", outbox,
                        repository -> repository.oldestPendingCreatedAt()
                                .map(created -> (double) Duration.between(created, Instant.now()).toSeconds())
                                .orElse(0d))
                .description("Age of the oldest unpublished outbox record").register(registry);
    }

    public void ingressAccepted() {
        accepted.increment();
    }

    public void ingressDuplicate() {
        duplicate.increment();
    }

    public void ingressConflict() {
        conflict.increment();
    }

    public void ingressRejected(String code) {
        Counter.builder("eventflow.ingress.rejected")
                .description("Requests refused before any write")
                .tag("code", code)
                .register(registry)
                .increment();
    }

    public void outboxPublished() {
        published.increment();
    }

    public void outboxDeferred() {
        deferred.increment();
    }

    public void outboxExhausted() {
        exhausted.increment();
    }

    public void recordIngestDuration(Duration duration) {
        ingestTimer.record(duration);
    }

    public void deliverySucceeded() {
        deliverySucceeded.increment();
    }

    public void deliveryFailed() {
        deliveryFailed.increment();
    }

    public void deliveryRetried() {
        deliveryRetried.increment();
    }
}
