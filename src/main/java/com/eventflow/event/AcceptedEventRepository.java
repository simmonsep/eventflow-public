package com.eventflow.event;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Writes and reads accepted events.
 *
 * <p>The insert is intentionally a plain statement: it is called inside the same transaction that
 * writes the outbox row, and a unique violation is the signal that the caller has to look up the
 * event that already owns this idempotency key.</p>
 */
@Repository
public class AcceptedEventRepository {

    private final JdbcTemplate jdbc;

    public AcceptedEventRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(NewAcceptedEvent event) {
        jdbc.update("""
                insert into accepted_event (id, workspace_id, source_id, external_idempotency_key,
                                            payload_digest, event_type, event_version, occurred_at,
                                            received_at, correlation_id, raw_payload, payload_bytes, status)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, cast(? as jsonb), ?, 'ACCEPTED')
                """,
                event.id(),
                event.workspaceId(),
                event.sourceId(),
                event.idempotencyKey(),
                event.payloadDigest(),
                event.eventType(),
                event.eventVersion(),
                event.occurredAt() == null ? null : Timestamp.from(event.occurredAt()),
                Timestamp.from(event.receivedAt()),
                event.correlationId(),
                event.rawPayload(),
                event.payloadBytes());
    }

    /** The row that already owns this {@code (workspace, source, key)} triple, if any. */
    public Optional<ExistingEvent> findExisting(UUID workspaceId, UUID sourceId, String idempotencyKey) {
        List<ExistingEvent> rows = jdbc.query("""
                        select id, payload_digest, received_at
                        from accepted_event
                        where workspace_id = ? and source_id = ? and external_idempotency_key = ?
                        """,
                (rs, rowNum) -> new ExistingEvent(
                        rs.getObject("id", UUID.class),
                        rs.getString("payload_digest"),
                        rs.getTimestamp("received_at").toInstant()),
                workspaceId, sourceId, idempotencyKey);
        return rows.stream().findFirst();
    }

    public Optional<AcceptedEventView> findById(UUID id) {
        List<AcceptedEventView> rows = jdbc.query("""
                        select id, source_id, external_idempotency_key, payload_digest, event_type,
                               event_version, occurred_at, received_at, correlation_id, payload_bytes, status
                        from accepted_event where id = ?
                        """,
                (rs, rowNum) -> new AcceptedEventView(
                        rs.getObject("id", UUID.class),
                        rs.getObject("source_id", UUID.class),
                        rs.getString("external_idempotency_key"),
                        rs.getString("payload_digest"),
                        rs.getString("event_type"),
                        rs.getString("event_version"),
                        rs.getTimestamp("occurred_at") == null ? null : rs.getTimestamp("occurred_at").toInstant(),
                        rs.getTimestamp("received_at").toInstant(),
                        rs.getString("correlation_id"),
                        rs.getInt("payload_bytes"),
                        rs.getString("status")),
                id);
        return rows.stream().findFirst();
    }

    public long count() {
        Long count = jdbc.queryForObject("select count(*) from accepted_event", Long.class);
        return count == null ? 0 : count;
    }

    public record ExistingEvent(UUID id, String payloadDigest, Instant receivedAt) {
    }

    /** Flattened read model used by the query API and the tests. */
    public record AcceptedEventView(
            UUID id,
            UUID sourceId,
            String idempotencyKey,
            String payloadDigest,
            String eventType,
            String eventVersion,
            Instant occurredAt,
            Instant receivedAt,
            String correlationId,
            int payloadBytes,
            String status) {
    }
}
