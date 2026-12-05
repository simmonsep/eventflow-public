package com.eventflow.replay;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Replays a past event to the targets it was originally routed to.
 *
 * <p>Three rules shape this class:</p>
 *
 * <p><b>The event id is preserved, the delivery id is not.</b> A replay is a new attempt at
 * delivery, not a new event: consumers dedupe on the event, receivers dedupe on the delivery. Reusing
 * the delivery id would make a receiver silently drop the replay.</p>
 *
 * <p><b>The preview is computed from the stored decision, not from the live rules.</b> What the
 * operator is asked to confirm is "these targets, at these addresses, right now" — including the
 * targets that have since been disabled or whose URL moved.</p>
 *
 * <p><b>Confirming twice with the same key is the same batch.</b> A browser retry or a double click
 * must not double the fan-out, so the batch carries an idempotency key with a unique constraint.</p>
 */
@Service
public class ReplayService {

    private final JdbcTemplate jdbc;

    public ReplayService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** What a replay of this event would do right now, as seen from one workspace. */
    public ReplayPreview preview(UUID eventId, UUID workspaceId) {
        List<TargetImpact> impacts = new ArrayList<>();
        for (var row : jdbc.query("""
                        select d.target_id, t.target_key, t.url as current_url, t.enabled,
                               min(d.target_url_snapshot) as snapshot_url, count(*) as rules
                        from route_decision d
                        join delivery_target t on t.id = d.target_id
                        join accepted_event e on e.id = d.event_id
                        where d.event_id = ? and e.workspace_id = ?
                        group by d.target_id, t.target_key, t.url, t.enabled
                        order by t.target_key
                        """,
                (rs, rowNum) -> new Object[]{
                        rs.getObject("target_id", UUID.class),
                        rs.getString("target_key"),
                        rs.getString("current_url"),
                        rs.getString("snapshot_url"),
                        rs.getBoolean("enabled"),
                        rs.getInt("rules")},
                eventId, workspaceId)) {
            UUID targetId = (UUID) row[0];
            String currentUrl = (String) row[2];
            String snapshotUrl = (String) row[3];
            impacts.add(new TargetImpact(targetId, (String) row[1], currentUrl, snapshotUrl,
                    !java.util.Objects.equals(currentUrl, snapshotUrl),
                    (Boolean) row[4], (Integer) row[5]));
        }
        return new ReplayPreview(eventId, impacts.size(), impacts);
    }

    /** @return true when the event exists and belongs to this workspace */
    public boolean ownsEvent(UUID eventId, UUID workspaceId) {
        Boolean exists = jdbc.queryForObject(
                "select exists (select 1 from accepted_event where id = ? and workspace_id = ?)",
                Boolean.class, eventId, workspaceId);
        return Boolean.TRUE.equals(exists);
    }

    /**
     * Creates the batch and its deliveries.
     *
     * @param idempotencyKey optional; when it matches an existing batch for the workspace, that batch
     *                       is returned instead of creating a second one
     */
    @Transactional
    public ReplayResult replay(UUID eventId, UUID workspaceId, String requestedBy, String reason,
                               String idempotencyKey) {
        if (!ownsEvent(eventId, workspaceId)) {
            throw new com.eventflow.common.NotFoundException("event " + eventId + " not found");
        }
        if (idempotencyKey != null && !idempotencyKey.isBlank()) {
            Optional<ReplayResult> existing = jdbc.query("""
                            select id, event_count, delivery_count, created_at
                            from replay_batch where workspace_id = ? and idempotency_key = ?
                            """,
                    (rs, rowNum) -> new ReplayResult(
                            rs.getObject("id", UUID.class),
                            rs.getInt("event_count"),
                            rs.getInt("delivery_count"),
                            rs.getTimestamp("created_at").toInstant(),
                            true),
                    workspaceId, idempotencyKey).stream().findFirst();
            if (existing.isPresent()) {
                return existing.get();
            }
        }

        UUID batchId = UUID.randomUUID();
        jdbc.update("""
                insert into replay_batch (id, workspace_id, requested_by, reason, idempotency_key)
                values (?, ?, ?, ?, ?)
                """, batchId, workspaceId,
                requestedBy == null || requestedBy.isBlank() ? "anonymous" : requestedBy,
                reason, idempotencyKey);

        int created = jdbc.update("""
                insert into delivery (id, workspace_id, event_id, target_id, route_decision_id,
                                      replay_batch_id)
                select gen_random_uuid(), ?, d.event_id, d.target_id, d.id, ?
                from route_decision d
                where d.event_id = ?
                on conflict (replay_batch_id, event_id, target_id)
                    where replay_batch_id is not null do nothing
                """, workspaceId, batchId, eventId);

        jdbc.update("""
                update replay_batch set event_count = 1, delivery_count = ? where id = ?
                """, created, batchId);

        Instant createdAt = jdbc.queryForObject(
                "select created_at from replay_batch where id = ?", java.sql.Timestamp.class, batchId)
                .toInstant();
        return new ReplayResult(batchId, 1, created, createdAt, false);
    }

    public List<ReplayResult> batches(UUID eventId) {
        return jdbc.query("""
                        select b.id, b.event_count, b.delivery_count, b.created_at
                        from replay_batch b
                        join delivery d on d.replay_batch_id = b.id
                        where d.event_id = ?
                        group by b.id, b.event_count, b.delivery_count, b.created_at
                        order by b.created_at desc
                        """,
                (rs, rowNum) -> new ReplayResult(
                        rs.getObject("id", UUID.class),
                        rs.getInt("event_count"),
                        rs.getInt("delivery_count"),
                        rs.getTimestamp("created_at").toInstant(),
                        false),
                eventId);
    }

    public List<ReplayResult> batches(UUID eventId, UUID workspaceId) {
        return jdbc.query("""
                        select b.id, b.event_count, b.delivery_count, b.created_at
                        from replay_batch b
                        join delivery d on d.replay_batch_id = b.id
                        join accepted_event e on e.id = d.event_id
                        where d.event_id = ? and e.workspace_id = ?
                        group by b.id, b.event_count, b.delivery_count, b.created_at
                        order by b.created_at desc
                        """,
                (rs, rowNum) -> new ReplayResult(
                        rs.getObject("id", UUID.class),
                        rs.getInt("event_count"),
                        rs.getInt("delivery_count"),
                        rs.getTimestamp("created_at").toInstant(),
                        false),
                eventId, workspaceId);
    }

    /**
     * @param urlChanged true when the target's current URL differs from the one the event was
     *                   originally sent to — the operator has to see this before confirming
     */
    public record TargetImpact(
            UUID targetId,
            String targetKey,
            String currentUrl,
            String snapshotUrl,
            boolean urlChanged,
            boolean enabled,
            int matchedRules) {
    }

    public record ReplayPreview(UUID eventId, int targets, List<TargetImpact> impacts) {
    }

    public record ReplayResult(
            UUID batchId,
            int eventCount,
            int deliveryCount,
            Instant createdAt,
            boolean existingBatch) {
    }
}
