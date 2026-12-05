package com.eventflow.diagnosis;

import com.eventflow.config.EventFlowProperties;
import jakarta.annotation.PreDestroy;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Claims queued diagnoses and runs them under a wall clock.
 *
 * <p>Two guards, for two different failures. The wall clock stops a model that never returns; the
 * reaper stops a run whose thread died with the process. Between them, a row cannot sit in RUNNING
 * forever — which matters because RUNNING is what the UI polls.</p>
 *
 * <p>Concurrency is a configured ceiling rather than a pool size someone guessed: a diagnosis holds a
 * model call and a handful of reads, and on the dev host the budget is one or two at a time, not one
 * per event.</p>
 */
@Component
public class DiagnosisWorker {

    private static final Logger log = LoggerFactory.getLogger(DiagnosisWorker.class);

    private final DiagnosisRepository runs;
    private final DiagnosisRunner runner;
    private final EventFlowProperties properties;
    private final ExecutorService pool;
    private final ScheduledExecutorService watchdog;
    private final Set<UUID> inflight = ConcurrentHashMap.newKeySet();

    public DiagnosisWorker(DiagnosisRepository runs, DiagnosisRunner runner,
                           EventFlowProperties properties) {
        this.runs = runs;
        this.runner = runner;
        this.properties = properties;
        int concurrency = properties.ai().maxConcurrency();
        this.pool = Executors.newFixedThreadPool(concurrency, runnable -> {
            Thread thread = new Thread(runnable, "eventflow-diagnosis");
            thread.setDaemon(true);
            return thread;
        });
        this.watchdog = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "eventflow-diagnosis-watchdog");
            thread.setDaemon(true);
            return thread;
        });
    }

    @PreDestroy
    void shutdown() {
        pool.shutdownNow();
        watchdog.shutdownNow();
    }

    @Scheduled(fixedDelayString = "${eventflow.ai.poll-interval:500ms}")
    public void poll() {
        if (!properties.ai().enabled() || !properties.ai().workerEnabled()) {
            return;
        }
        try {
            pollOnce();
        } catch (RuntimeException e) {
            // A failed cycle must not kill the scheduler; the row is still QUEUED and claimable.
            log.warn("diagnosis cycle failed", e);
        }
    }

    /**
     * Claims as many runs as the concurrency ceiling allows.
     *
     * <p>Public so tests drive it directly instead of waiting for a 500 ms tick, like
     * {@code OutboxRelay.relayOnce()} and {@code DeliveryWorker.pollOnce()}.</p>
     */
    public int pollOnce() {
        int free = properties.ai().maxConcurrency() - inflight.size();
        int dispatched = 0;
        for (int i = 0; i < free; i++) {
            var claimed = runs.claimNext();
            if (claimed.isEmpty()) {
                break;
            }
            dispatch(claimed.get());
            dispatched++;
        }
        return dispatched;
    }

    private void dispatch(UUID runId) {
        inflight.add(runId);
        Future<?> future = pool.submit(() -> {
            try {
                runner.run(runId);
            } catch (RuntimeException e) {
                log.warn("diagnosis {} failed to run", runId, e);
                runs.finishIfRunning(runId, DiagnosisStatus.FAILED, "RUNNER_ERROR", e.toString(), 0);
            } finally {
                inflight.remove(runId);
            }
        });
        long timeoutMs = properties.ai().timeout().toMillis();
        watchdog.schedule(() -> {
            if (!future.isDone()) {
                // The runner checks its own deadline between turns; this catches the turn that
                // never comes back. finishIfRunning is what keeps a run that finished a moment ago
                // from being relabelled as a timeout.
                future.cancel(true);
                boolean marked = runs.finishIfRunning(runId, DiagnosisStatus.DEGRADED, "TIMEOUT",
                        "the run exceeded its " + timeoutMs + "ms wall clock", 0);
                if (marked) {
                    log.warn("diagnosis {} timed out after {}ms", runId, timeoutMs);
                }
            }
        }, timeoutMs + 250, TimeUnit.MILLISECONDS);
    }

    /** Fails runs left RUNNING by a dead worker. Runs on its own slow cadence. */
    @Scheduled(fixedDelay = 60000L, initialDelay = 60000L)
    public void reap() {
        if (!properties.ai().enabled()) {
            return;
        }
        Instant cutoff = Instant.now().minus(properties.ai().staleAfter());
        int reaped = runs.reapStale(cutoff);
        if (reaped > 0) {
            log.warn("reaped {} stale diagnosis run(s) started before {}", reaped, cutoff);
        }
    }
}
