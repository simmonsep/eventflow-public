package com.eventflow.delivery;

import com.eventflow.config.EventFlowProperties;
import com.eventflow.observability.IngestMetrics;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Calls delivery targets.
 *
 * <p>Three things are worth reading carefully here.</p>
 *
 * <p><b>The lease, not the thread, owns the delivery.</b> The claim happens in its own short
 * transaction; the HTTP call happens outside any transaction; the write-back carries the lease
 * version the worker was given. A worker that hangs past its lease cannot overwrite the outcome
 * another worker has already written.</p>
 *
 * <p><b>Per-target concurrency is enforced before dispatch.</b> A delivery that would push its target
 * over {@code maxConcurrency} is handed back with a short delay instead of being queued, so a slow
 * receiver only ever occupies its own slots. That is the isolation the brief asks for, and it is
 * testable: a stalled target keeps failing while a healthy one keeps succeeding.</p>
 *
 * <p><b>Automatic retries stop for two reasons, and both are recorded.</b> Either the target's
 * {@code maxAttempts} is spent, or the delivery has been alive longer than
 * {@code maxTotalLifetime}. The second one exists because attempts alone let a target with a long
 * backoff keep a delivery alive for hours.</p>
 */
@Component
public class DeliveryWorker {

    private static final Logger log = LoggerFactory.getLogger(DeliveryWorker.class);

    private final DeliveryRepository deliveries;
    private final DeliveryTargetRepository targets;
    private final DeliveryAttemptRepository attempts;
    private final TargetSender sender;
    private final EventFlowProperties properties;
    private final IngestMetrics metrics;
    private final Clock clock;
    private final String leaseOwner = "worker-" + UUID.randomUUID().toString().substring(0, 8);
    private final ExecutorService pool;
    private final Map<UUID, AtomicInteger> inflight = new ConcurrentHashMap<>();

    public DeliveryWorker(DeliveryRepository deliveries,
                          DeliveryTargetRepository targets,
                          DeliveryAttemptRepository attempts,
                          TargetSender sender,
                          EventFlowProperties properties,
                          IngestMetrics metrics,
                          Clock clock) {
        this.deliveries = deliveries;
        this.targets = targets;
        this.attempts = attempts;
        this.sender = sender;
        this.properties = properties;
        this.metrics = metrics;
        this.clock = clock;
        // Sized for the demo host: enough threads that one stalled target cannot occupy them all,
        // small enough that the 1.28 GiB container is not thread-bound.
        this.pool = Executors.newFixedThreadPool(16, runnable -> {
            Thread thread = new Thread(runnable, "eventflow-delivery");
            thread.setDaemon(true);
            return thread;
        });
    }

    @PreDestroy
    void shutdown() {
        pool.shutdownNow();
    }

    /**
     * How many claim-and-dispatch rounds one wake may run. Bounded because the scheduler thread is
     * shared: eight rounds of twenty is a hundred and sixty deliveries started per wake, which is
     * several seconds of work at the rate this worker sustains.
     */
    private static final int MAX_ROUNDS_PER_WAKE = 8;

    /** Rounds the last wake ran. A test seam, like {@link #pollOnce()} being public. */
    int lastRounds;

    @Scheduled(fixedDelayString = "${eventflow.delivery.poll-interval:300ms}")
    public void poll() {
        if (properties.delivery() == null || !properties.delivery().workerEnabled()) {
            return;
        }
        try {
            int total = drain();
            if (total > 0) {
                log.debug("dispatched {} deliveries in {} rounds", total, lastRounds);
            }
        } catch (RuntimeException e) {
            // A failed cycle must not kill the scheduler; the rows are still claimable next time.
            log.warn("delivery cycle failed", e);
        }
    }

    /**
     * Claim and dispatch until a round starts nothing.
     *
     * <p>`fixedDelay` is measured from the end of the previous cycle, so a worker that has just
     * started twenty deliveries waits three hundred milliseconds before looking again - even when
     * the queue behind them is full. The measurement that found this: the HTTP attempt stayed at
     * five milliseconds at every rate while the wait for a first attempt went from 339 ms at five
     * events a second to 30 s at thirty, and setting the interval to 100 ms moved the sustainable
     * rate from twenty to thirty. So the loop does not sleep while it has just proved there is work
     * it can start. Package-private, like {@link #pollOnce()}: the tests drive it by hand.
     *
     * @return how many deliveries were dispatched
     */
    int drain() {
        int total = 0;
        int rounds = 0;
        int dispatched;
        do {
            dispatched = pollOnce();
            total += dispatched;
            rounds++;
        } while (dispatched > 0 && rounds < MAX_ROUNDS_PER_WAKE);
        lastRounds = rounds;
        return total;
    }

    /**
     * One claim-dispatch cycle. Public so tests can drive it deterministically instead of waiting for
     * the scheduler, exactly like {@code OutboxRelay.relayOnce()}.
     *
     * @return how many deliveries were dispatched to the pool
     */
    public int pollOnce() {
        EventFlowProperties.Delivery config = properties.delivery();
        List<DeliveryRecord> claimed = deliveries.claim(
                config.batchSize(), leaseOwner, config.leaseDuration());
        int dispatched = 0;
        for (DeliveryRecord record : claimed) {
            DeliveryTarget target;
            try {
                target = targets.findById(record.targetId()).orElse(null);
            } catch (RuntimeException e) {
                log.warn("cannot load target for delivery {}: {}", record.id(), e.toString());
                deliveries.reschedule(record.id(), record.leaseVersion(),
                        clock.instant().plusSeconds(5), 0, "target lookup failed: " + e.getMessage());
                continue;
            }
            if (target == null || !target.enabled()) {
                // Disabled after the event was routed: fail it with a reason rather than sending.
                attempts.insert(record.id(), record.attemptRound(), record.attempts() + 1,
                        clock.instant(), clock.instant(), "BLOCKED", null, "TARGET_DISABLED",
                        "target is disabled or missing", 0);
                deliveries.markFailed(record.id(), record.leaseVersion(), 0,
                        "target disabled or missing");
                metrics.deliveryFailed();
                continue;
            }
            AtomicInteger slots = inflight.computeIfAbsent(record.targetId(), key -> new AtomicInteger());
            if (slots.incrementAndGet() > target.maxConcurrency()) {
                slots.decrementAndGet();
                // Over the target's limit: hand it back with a short delay so another target is not
                // held up by this one, and so the delivery is not lost.
                deliveries.reschedule(record.id(), record.leaseVersion(),
                        clock.instant().plusMillis(200), 0, "target at max concurrency");
                continue;
            }
            pool.submit(() -> {
                try {
                    attempt(record, target);
                } catch (RuntimeException e) {
                    log.error("delivery {} failed unexpectedly", record.id(), e);
                } finally {
                    slots.decrementAndGet();
                }
            });
            dispatched++;
        }
        return dispatched;
    }

    private void attempt(DeliveryRecord record, DeliveryTarget target) {
        Instant startedAt = clock.instant();
        SendOutcome outcome = sender.send(record, target);
        Instant finishedAt = clock.instant();
        int durationMs = (int) Duration.between(startedAt, finishedAt).toMillis();
        int attemptNo = record.attempts() + 1;

        attempts.insert(record.id(), record.attemptRound(), attemptNo, startedAt, finishedAt,
                outcome.outcome().name(), outcome.statusCode(), outcome.errorClass(),
                outcome.detail(), durationMs);

        switch (outcome.outcome()) {
            case SUCCESS -> {
                if (deliveries.markSucceeded(record.id(), record.leaseVersion(),
                        outcome.statusCode() == null ? 0 : outcome.statusCode())) {
                    metrics.deliverySucceeded();
                }
            }
            case BLOCKED, PERMANENT -> {
                if (deliveries.markFailed(record.id(), record.leaseVersion(),
                        outcome.statusCode() == null ? 0 : outcome.statusCode(),
                        describe(outcome))) {
                    metrics.deliveryFailed();
                }
            }
            case RETRYABLE -> {
                boolean attemptsExhausted = attemptNo >= target.maxAttempts();
                boolean lifetimeExhausted = record.createdAt()
                        .plus(properties.delivery().maxTotalLifetime())
                        .isBefore(finishedAt);
                if (attemptsExhausted || lifetimeExhausted) {
                    String reason = attemptsExhausted ? "max attempts reached" : "max lifetime reached";
                    if (deliveries.markFailed(record.id(), record.leaseVersion(),
                            outcome.statusCode() == null ? 0 : outcome.statusCode(),
                            describe(outcome) + " (" + reason + ")")) {
                        metrics.deliveryFailed();
                    }
                } else {
                    Instant next = Backoff.next(finishedAt, attemptNo, outcome.retryAfter());
                    if (deliveries.reschedule(record.id(), record.leaseVersion(), next,
                            outcome.statusCode() == null ? 0 : outcome.statusCode(),
                            describe(outcome))) {
                        metrics.deliveryRetried();
                    }
                }
            }
        }
    }

    private static String describe(SendOutcome outcome) {
        StringBuilder text = new StringBuilder();
        if (outcome.errorClass() != null) {
            text.append(outcome.errorClass());
        }
        if (outcome.statusCode() != null) {
            text.append(text.isEmpty() ? "" : " ").append("status=").append(outcome.statusCode());
        }
        if (outcome.detail() != null) {
            text.append(text.isEmpty() ? "" : ": ").append(outcome.detail());
        }
        return text.toString();
    }
}
