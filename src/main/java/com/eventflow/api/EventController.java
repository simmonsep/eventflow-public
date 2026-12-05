package com.eventflow.api;

import com.eventflow.common.PayloadShape;
import com.eventflow.delivery.DeliveryAttemptRepository;
import com.eventflow.delivery.DeliveryRepository;
import com.eventflow.replay.ReplayService;
import com.eventflow.workbench.EventQueryRepository;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The event inbox and one event's full story.
 *
 * <p>One detail call returns everything the timeline needs — the event, the routing run, the
 * decisions with the rule version and URL they used, and each delivery with its attempts. The
 * workbench could make four calls, but then four things can disagree while they are on screen.</p>
 */
@RestController
@RequestMapping("/api")
public class EventController {

    private static final int DEFAULT_LIMIT = 25;
    private static final int MAX_LIMIT = 100;

    private final EventQueryRepository events;
    private final DeliveryRepository deliveries;
    private final DeliveryAttemptRepository attempts;
    private final ReplayService replays;
    private final WorkspaceResolver workspaces;

    public EventController(EventQueryRepository events, DeliveryRepository deliveries,
                           DeliveryAttemptRepository attempts, ReplayService replays,
                           WorkspaceResolver workspaces) {
        this.events = events;
        this.deliveries = deliveries;
        this.attempts = attempts;
        this.replays = replays;
        this.workspaces = workspaces;
    }

    @GetMapping("/events")
    public EventQueryRepository.Page list(
            @RequestParam(required = false) String sourceKey,
            @RequestParam(required = false) String eventType,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant before,
            @RequestParam(defaultValue = "" + DEFAULT_LIMIT) int limit) {
        int capped = Math.max(1, Math.min(MAX_LIMIT, limit));
        List<EventQueryRepository.EventRow> rows = events.list(workspaces.currentWorkspace(),
                new EventQueryRepository.Filter(sourceKey, eventType, status, before, capped));
        // A full page implies there may be more; the cursor is the oldest row's receivedAt.
        Instant nextBefore = rows.size() == capped ? rows.get(rows.size() - 1).receivedAt() : null;
        return new EventQueryRepository.Page(rows, nextBefore);
    }

    @GetMapping("/events/{id}")
    public ResponseEntity<?> detail(@PathVariable UUID id) {
        UUID workspaceId = workspaces.currentWorkspace();
        var detail = events.detail(id, workspaceId).orElse(null);
        if (detail == null) {
            return ResponseEntity.notFound().build();
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("event", eventSummary(detail));
        // What replaces the body itself. A webhook body is the sender's data, and it reaches this
        // response whether or not the page unfolds it, so the choice that matters is made here
        // rather than in a <details> element.
        body.put("payloadSummary", payloadSummary(detail));
        body.put("routingRun", events.routingRun(id).orElse(null));
        body.put("decisions", events.decisions(id));
        List<DeliveryRepository.DeliveryView> eventDeliveries = deliveries.findByEvent(id, workspaceId);
        body.put("deliveries", eventDeliveries);
        body.put("replays", replays.batches(id, workspaceId));
        // Attempts for every delivery in one map: the timeline renders attempts under each row and
        // should not need a request per delivery to do it.
        Map<UUID, List<DeliveryAttemptRepository.Attempt>> attemptsByDelivery = new LinkedHashMap<>();
        for (DeliveryRepository.DeliveryView delivery : eventDeliveries) {
            attemptsByDelivery.put(delivery.id(), attempts.findByDelivery(delivery.id()));
        }
        body.put("attempts", attemptsByDelivery);
        return ResponseEntity.ok(body);
    }

    /**
     * The event as the interface may see it.
     *
     * <p>Built field by field rather than serialising {@code EventDetail}, because that record has
     * a {@code rawPayload} component and a DTO that happens to carry the field is exactly how the
     * body used to reach the browser - folded in the page, sent in full on the wire. The stored
     * bytes are unchanged; what changes is who is handed them.</p>
     */
    private static Map<String, Object> eventSummary(EventQueryRepository.EventDetail detail) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("id", detail.id());
        event.put("eventType", detail.eventType());
        event.put("eventVersion", detail.eventVersion());
        event.put("status", detail.status());
        event.put("receivedAt", detail.receivedAt());
        event.put("occurredAt", detail.occurredAt());
        event.put("correlationId", detail.correlationId());
        event.put("payloadBytes", detail.payloadBytes());
        event.put("payloadDigest", detail.payloadDigest());
        event.put("sourceKey", detail.sourceKey());
        event.put("sourceName", detail.sourceName());
        event.put("adapter", detail.adapter());
        return event;
    }

    /**
     * The shape of the body: every leaf's path, type and (for strings) length, plus the digest and
     * the size. No values — see {@link PayloadShape} for why there is no masking rule to get wrong.
     */
    private Map<String, Object> payloadSummary(EventQueryRepository.EventDetail detail) {
        return PayloadShape.of(detail.rawPayload(), detail.payloadBytes(), detail.payloadDigest());
    }

}
