package com.eventflow.replay;

import static org.assertj.core.api.Assertions.assertThat;

import com.eventflow.delivery.DeliveryRepository;
import com.eventflow.delivery.DeliveryTargetRepository;
import com.eventflow.routing.RoutingRuleRepository;
import com.eventflow.routing.RoutingService;
import com.eventflow.support.IntegrationSupport;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Replay against a real database.
 *
 * <p>The point of these tests is the identity rules: the event keeps its id, the delivery gets a new
 * one, the original delivery is untouched, and confirming the same batch twice does not double the
 * fan-out.</p>
 */
@SpringBootTest
class ReplayIT extends IntegrationSupport {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    private ReplayService replays;
    @Autowired
    private RoutingService routing;
    @Autowired
    private RoutingRuleRepository rules;
    @Autowired
    private DeliveryTargetRepository targets;
    @Autowired
    private DeliveryRepository deliveries;
    @Autowired
    private JdbcTemplate jdbc;

    private UUID workspaceId;
    private UUID sourceId;
    private UUID eventId;
    private UUID targetA;
    private UUID targetB;

    @BeforeEach
    void setUp() {
        truncate(jdbc);
        workspaceId = UUID.randomUUID();
        jdbc.update("insert into workspace (id, slug, name) values (?, ?, ?)",
                workspaceId, "it-" + workspaceId.toString().substring(0, 8), "it");
        sourceId = UUID.randomUUID();
        jdbc.update("""
                insert into event_source (id, workspace_id, source_key, name, adapter,
                                          signing_secret_ciphertext)
                values (?, ?, ?, ?, 'GENERIC', 'enc:v1:unused')
                """, sourceId, workspaceId, "src-" + sourceId.toString().substring(0, 8), "it source");

        targetA = target("alpha");
        targetB = target("beta");
        rules.insert(UUID.randomUUID(), workspaceId, "both", 100, null, "ci.*", "{}", targetA);
        rules.insert(UUID.randomUUID(), workspaceId, "both again", 100, null, "ci.*", "{}", targetB);

        eventId = UUID.randomUUID();
        jdbc.update("""
                insert into accepted_event (id, workspace_id, source_id, external_idempotency_key,
                                            payload_digest, event_type, received_at, raw_payload,
                                            payload_bytes, status)
                values (?, ?, ?, ?, ?, 'ci.completed', now(), cast(? as jsonb), ?, 'ACCEPTED')
                """, eventId, workspaceId, sourceId, "key-" + eventId, "digest-" + eventId,
                "{\"action\":\"completed\"}", 22);
        routing.route(eventId, workspaceId, sourceId, "ci.completed", json("{\"action\":\"completed\"}"));
    }

    @Test
    @DisplayName("the preview lists both original targets and notices when a URL moved")
    void previewShowsTheImpact() {
        ReplayService.ReplayPreview preview = replays.preview(eventId, workspaceId);
        assertThat(preview.targets()).isEqualTo(2);
        assertThat(preview.impacts()).allMatch(i -> !i.urlChanged());

        jdbc.update("update delivery_target set url = 'https://moved.example/hook' where id = ?", targetA);
        ReplayService.ReplayPreview after = replays.preview(eventId, workspaceId);
        assertThat(after.impacts()).anyMatch(i -> i.urlChanged())
                .anyMatch(i -> !i.urlChanged());
    }

    @Test
    @DisplayName("a replay creates new deliveries for the same event and leaves the originals alone")
    void replayCreatesNewDeliveries() {
        List<DeliveryRepository.DeliveryView> before = deliveries.findByEvent(eventId);
        assertThat(before).hasSize(2);

        ReplayService.ReplayResult result = replays.replay(
                eventId, workspaceId, "alice", "receiver was down", null);

        assertThat(result.deliveryCount()).isEqualTo(2);
        List<DeliveryRepository.DeliveryView> after = deliveries.findByEvent(eventId);
        assertThat(after).hasSize(4);

        // The original two are untouched and still belong to no batch.
        assertThat(after.stream().filter(d -> d.replayBatchId() == null)).hasSize(2);
        // The new two carry the batch, the same event id, and different delivery ids.
        List<DeliveryRepository.DeliveryView> replayed =
                after.stream().filter(d -> d.replayBatchId() != null).toList();
        assertThat(replayed).hasSize(2)
                .allMatch(d -> d.eventId().equals(eventId))
                .allMatch(d -> result.batchId().equals(d.replayBatchId()));
        assertThat(replayed.stream().map(DeliveryRepository.DeliveryView::id))
                .doesNotContainAnyElementsOf(before.stream()
                        .map(DeliveryRepository.DeliveryView::id).toList());
    }

    @Test
    @DisplayName("confirming the same batch twice does not double the fan-out")
    void replayIsIdempotent() {
        ReplayService.ReplayResult first = replays.replay(
                eventId, workspaceId, "alice", "first", "batch-key-1");
        ReplayService.ReplayResult second = replays.replay(
                eventId, workspaceId, "alice", "retry of the request", "batch-key-1");

        assertThat(second.batchId()).isEqualTo(first.batchId());
        assertThat(second.existingBatch()).isTrue();
        assertThat(deliveries.findByEvent(eventId)).hasSize(4);
    }

    @Test
    @DisplayName("an event that was never routed has nothing to replay")
    void unroutedEventHasNoImpact() {
        UUID quietEvent = UUID.randomUUID();
        jdbc.update("""
                insert into accepted_event (id, workspace_id, source_id, external_idempotency_key,
                                            payload_digest, event_type, received_at, raw_payload,
                                            payload_bytes, status)
                values (?, ?, ?, ?, ?, 'user.created', now(), cast(? as jsonb), ?, 'ACCEPTED')
                """, quietEvent, workspaceId, sourceId, "key-" + quietEvent, "digest-" + quietEvent,
                "{\"action\":\"created\"}", 20);

        assertThat(replays.preview(quietEvent, workspaceId).targets()).isZero();
    }

    @Test
    @DisplayName("a replay to a disabled target is still created, so the failure is visible")
    void replayToDisabledTargetIsStillRecorded() {
        jdbc.update("update delivery_target set enabled = false where id = ?", targetB);
        ReplayService.ReplayResult result = replays.replay(
                eventId, workspaceId, "alice", "target disabled", null);

        assertThat(result.deliveryCount()).isEqualTo(2);
        // Both rows exist; the worker will fail the disabled one with a reason instead of skipping it
        // silently, which is what makes the timeline answerable.
        assertThat(jdbc.queryForObject("""
                select count(*) from delivery where event_id = ? and replay_batch_id = ?
                """, Integer.class, eventId, result.batchId())).isEqualTo(2);
    }

    private UUID target(String key) {
        UUID id = UUID.randomUUID();
        targets.insert(id, workspaceId, key, key, "HTTP", "http://127.0.0.1:9/" + key,
                "it-secret", 4, 2000, 3);
        return id;
    }

    private static com.fasterxml.jackson.databind.JsonNode json(String raw) {
        try {
            return JSON.readTree(raw);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
