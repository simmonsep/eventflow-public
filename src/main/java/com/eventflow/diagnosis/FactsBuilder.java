package com.eventflow.diagnosis;

import com.eventflow.common.NotFoundException;
import com.eventflow.delivery.DeliveryAttemptRepository;
import com.eventflow.delivery.DeliveryRepository;
import com.eventflow.workbench.EventQueryRepository;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Turns one event's stored rows into {@link DiagnosisFacts}.
 *
 * <p>Reads go through the same repository the workbench uses, with the workspace passed in — so the
 * facts a diagnosis is built from cannot be wider than what the caller could have opened themselves.
 * The builder is the only place that computes a number the report is allowed to quote.</p>
 */
@Component
public class FactsBuilder {

    private final EventQueryRepository events;
    private final DeliveryRepository deliveries;
    private final DeliveryAttemptRepository attempts;

    public FactsBuilder(EventQueryRepository events, DeliveryRepository deliveries,
                        DeliveryAttemptRepository attempts) {
        this.events = events;
        this.deliveries = deliveries;
        this.attempts = attempts;
    }

    /** @throws NotFoundException when the event is not in this workspace */
    public DiagnosisFacts build(UUID eventId, UUID workspaceId) {
        EventQueryRepository.EventDetail event = events.requireDetail(eventId, workspaceId);

        DiagnosisFacts.RoutingFact routing = events.routingRun(eventId)
                .map(run -> new DiagnosisFacts.RoutingFact(
                        run.rulesEvaluated(), run.matchedCount(), run.routedAt()))
                .orElse(null);

        List<DiagnosisFacts.DecisionFact> decisions = events.decisions(eventId).stream()
                .map(d -> new DiagnosisFacts.DecisionFact(d.id(), d.ruleName(), d.ruleVersion(),
                        d.targetKey(), d.targetUrl(), d.decidedAt()))
                .toList();

        List<DeliveryRepository.DeliveryView> rows = deliveries.findByEvent(eventId, workspaceId);
        List<DiagnosisFacts.DeliveryFact> facts = new ArrayList<>(rows.size());
        List<Integer> durations = new ArrayList<>();
        Map<String, Integer> failureClasses = new LinkedHashMap<>();

        for (DeliveryRepository.DeliveryView row : rows) {
            List<DiagnosisFacts.AttemptFact> log = attempts.findByDelivery(row.id()).stream()
                    .map(a -> new DiagnosisFacts.AttemptFact(a.id(), a.round(), a.attemptNo(),
                            a.outcome(), a.statusCode(), a.errorClass(), a.durationMs(),
                            a.startedAt()))
                    .toList();
            for (DiagnosisFacts.AttemptFact attempt : log) {
                if (attempt.durationMs() != null) {
                    durations.add(attempt.durationMs());
                }
                // Not `outcome == FAILED`: the writer records how it failed (RETRYABLE, TIMEOUT,
                // CONNECTION, PERMANENT, BLOCKED) and only uses SUCCESS for the one that worked.
                // Filtering on FAILED classified nothing at all, and the report then had no failure
                // distribution to talk about.
                if (!"SUCCESS".equalsIgnoreCase(attempt.outcome()) && attempt.errorClass() != null) {
                    failureClasses.merge(attempt.errorClass(), 1, Integer::sum);
                }
            }
            facts.add(new DiagnosisFacts.DeliveryFact(row.id(), row.targetKey(), row.status(),
                    row.attempts(), row.attemptRound(), row.lastStatusCode(), row.lastError(),
                    row.nextAttemptAt(), row.createdAt(), row.completedAt(), log));
        }

        int succeeded = 0;
        int failed = 0;
        int pending = 0;
        int attemptCount = 0;
        for (DiagnosisFacts.DeliveryFact fact : facts) {
            attemptCount += fact.attemptLog().size();
            switch (fact.state()) {
                case "SUCCEEDED" -> succeeded++;
                case "FAILED" -> failed++;
                default -> pending++;
            }
        }
        // The success rate is over finished deliveries only. Counting a pending one as a failure
        // would make every report written during an incident read worse than the incident.
        int finished = succeeded + failed;
        Double successRate = finished == 0 ? null : (double) succeeded / finished;

        durations.sort(Comparator.naturalOrder());
        Integer p50 = durations.isEmpty() ? null : durations.get((durations.size() - 1) / 2);
        Integer max = durations.isEmpty() ? null : durations.get(durations.size() - 1);

        DiagnosisFacts.Aggregate aggregate = new DiagnosisFacts.Aggregate(
                facts.size(), succeeded, failed, pending, successRate, attemptCount,
                failureClasses, p50, max, routing != null);

        return new DiagnosisFacts(event.id(), event.eventType(), event.status(), event.receivedAt(),
                event.sourceKey(), event.correlationId(), event.payloadBytes(), event.payloadDigest(),
                routing, decisions, facts, aggregate);
    }
}
