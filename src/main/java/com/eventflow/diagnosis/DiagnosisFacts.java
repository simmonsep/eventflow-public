package com.eventflow.diagnosis;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Everything the server could establish about one event, computed before the model is asked
 * anything.
 *
 * <p>This record is the contract behind the report. The model does not count, average or classify
 * anything — it reads these numbers and writes sentences that cite them. That division is what makes
 * a wrong report auditable: either a number here is wrong (a bug in a query, provable) or a sentence
 * misread it (a bug in the model, visible by comparing against the same numbers).</p>
 *
 * <p>Note what is absent: the raw payload. The body is untrusted, potentially large and potentially
 * secret, so it is passed to the model separately, truncated and delimited, and is never written into
 * the stored facts.</p>
 */
public record DiagnosisFacts(
        UUID eventId,
        String eventType,
        String eventStatus,
        Instant receivedAt,
        String sourceKey,
        String correlationId,
        int payloadBytes,
        String payloadDigest,
        RoutingFact routing,
        List<DecisionFact> decisions,
        List<DeliveryFact> deliveries,
        Aggregate aggregate) {

    /** @param matched decisions that produced a delivery; zero means the rules let this event go */
    public record RoutingFact(int rulesEvaluated, int matched, Instant routedAt) {
    }

    public record DecisionFact(
            UUID id,
            String ruleName,
            int ruleVersion,
            String targetKey,
            String targetUrl,
            Instant decidedAt) {
    }

    /**
     * @param attempts     attempt count as the delivery row records it, so a report can say
     *                     "three attempts" without recounting
     * @param attemptLog   the individual attempts, oldest first; each has an id that can be cited
     * @param lastError    classified error of the last attempt, already truncated by the writer
     */
    public record DeliveryFact(
            UUID id,
            String targetKey,
            String state,
            int attempts,
            int round,
            Integer lastStatusCode,
            String lastError,
            Instant nextAttemptAt,
            Instant createdAt,
            Instant completedAt,
            List<AttemptFact> attemptLog) {
    }

    public record AttemptFact(
            UUID id,
            int round,
            int attemptNo,
            String outcome,
            Integer statusCode,
            String errorClass,
            Integer durationMs,
            Instant startedAt) {
    }

    /**
     * @param successRate null when nothing has finished yet — the honest answer, not zero
     * @param latencyP50Ms nearest-rank median of the recorded attempt durations, null when there
     *                     are none
     * @param failureClasses classifier to count, e.g. {@code HTTP_5XX -> 2}
     */
    public record Aggregate(
            int deliveries,
            int succeeded,
            int failed,
            int pending,
            Double successRate,
            int attempts,
            Map<String, Integer> failureClasses,
            Integer latencyP50Ms,
            Integer latencyMaxMs,
            boolean routed) {
    }
}
