package com.eventflow.delivery;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/**
 * The delivery store.
 *
 * <p>Same discipline as the outbox, for the same reason: claiming is a short transaction with
 * {@code for update skip locked}, the HTTP call happens outside any transaction, and every write-back
 * carries the {@code lease_version} the worker was given. A worker whose lease expired while the
 * receiver was slow updates zero rows instead of overwriting the outcome another worker already
 * recorded.</p>
 */
@Repository
public class DeliveryRepository {

    private final JdbcTemplate jdbc;

    private final RowMapper<DeliveryRecord> mapper = (rs, rowNum) -> new DeliveryRecord(
            rs.getObject("id", UUID.class),
            rs.getObject("workspace_id", UUID.class),
            rs.getObject("event_id", UUID.class),
            rs.getObject("target_id", UUID.class),
            rs.getObject("route_decision_id", UUID.class),
            rs.getString("event_type"),
            rs.getString("payload"),
            rs.getInt("attempts"),
            rs.getInt("attempt_round"),
            rs.getInt("lease_version"),
            rs.getTimestamp("created_at").toInstant());

    public DeliveryRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Grants a lease on up to {@code batchSize} due deliveries and returns them. */
    public List<DeliveryRecord> claim(int batchSize, String owner, Duration lease) {
        return jdbc.query("""
                        with claimable as (
                            select d.id
                            from delivery d
                            where d.status in ('PENDING', 'DELIVERING')
                              and d.next_attempt_at <= now()
                              and (d.lease_expires_at is null or d.lease_expires_at <= now())
                            order by d.next_attempt_at
                            limit ?
                            for update skip locked
                        )
                        update delivery target
                        set status = 'DELIVERING',
                            lease_owner = ?,
                            lease_expires_at = now() + (?::int * interval '1 millisecond'),
                            lease_version = target.lease_version + 1,
                            updated_at = now()
                        from claimable
                        where target.id = claimable.id
                        returning target.id, target.workspace_id, target.event_id, target.target_id,
                                  target.route_decision_id, target.attempts, target.attempt_round,
                                  target.lease_version, target.created_at,
                                  (select e.event_type from accepted_event e where e.id = target.event_id) as event_type,
                                  (select e.raw_payload::text from accepted_event e where e.id = target.event_id) as payload
                        """,
                mapper, batchSize, owner, (int) lease.toMillis());
    }

    /** @return false when the lease was no longer ours */
    public boolean markSucceeded(UUID id, int leaseVersion, int statusCode) {
        return jdbc.update("""
                update delivery
                set status = 'SUCCEEDED', attempts = attempts + 1, last_status_code = ?,
                    last_error = null, lease_owner = null, lease_expires_at = null,
                    completed_at = now(), updated_at = now()
                where id = ? and status = 'DELIVERING' and lease_version = ?
                """, statusCode, id, leaseVersion) == 1;
    }

    /** Terminal failure: the delivery will not be retried automatically any more. */
    public boolean markFailed(UUID id, int leaseVersion, int statusCode, String error) {
        return jdbc.update("""
                update delivery
                set status = 'FAILED', attempts = attempts + 1, last_status_code = ?,
                    last_error = ?, lease_owner = null, lease_expires_at = null,
                    completed_at = now(), updated_at = now()
                where id = ? and status = 'DELIVERING' and lease_version = ?
                """, statusCode, truncate(error), id, leaseVersion) == 1;
    }

    /** Retryable failure: give the delivery back and set the next attempt time. */
    public boolean reschedule(UUID id, int leaseVersion, Instant nextAttemptAt, int statusCode,
                              String error) {
        return jdbc.update("""
                update delivery
                set status = 'PENDING', attempts = attempts + 1, last_status_code = ?,
                    last_error = ?, next_attempt_at = ?, lease_owner = null, lease_expires_at = null,
                    updated_at = now()
                where id = ? and status = 'DELIVERING' and lease_version = ?
                """, statusCode, truncate(error), Timestamp.from(nextAttemptAt), id, leaseVersion) == 1;
    }

    /**
     * Reopens a terminal delivery for a manual retry.
     *
     * <p>The delivery id does not change — that is the contract the receiver deduplicates on. Only
     * the round is bumped, so the attempts of the previous round stay on the timeline.</p>
     *
     * @return the new round, or empty when the delivery is not in a state that can be retried
     */
    public Optional<Integer> reopenForRetry(UUID id) {
        List<Integer> rounds = jdbc.query("""
                        update delivery
                        set status = 'PENDING', next_attempt_at = now(),
                            attempt_round = attempt_round + 1,
                            lease_owner = null, lease_expires_at = null,
                            last_error = null, completed_at = null, updated_at = now()
                        where id = ? and status in ('FAILED', 'CANCELLED')
                        returning attempt_round
                        """,
                (rs, rowNum) -> rs.getInt("attempt_round"), id);
        return rounds.stream().findFirst();
    }

    /** @return false when the delivery does not exist in this workspace */
    public boolean existsInWorkspace(UUID id, UUID workspaceId) {
        Boolean exists = jdbc.queryForObject(
                "select exists (select 1 from delivery where id = ? and workspace_id = ?)",
                Boolean.class, id, workspaceId);
        return Boolean.TRUE.equals(exists);
    }

    public Optional<DeliveryView> findView(UUID id) {
        return views("d.id = ?", id).stream().findFirst();
    }

    /** Scoped read: a delivery id from another workspace is reported as missing, not as forbidden. */
    public Optional<DeliveryView> findView(UUID id, UUID workspaceId) {
        return views("d.id = ? and d.workspace_id = ?", id, workspaceId).stream().findFirst();
    }

    public List<DeliveryView> findByEvent(UUID eventId) {
        return views("d.event_id = ?", eventId);
    }

    public List<DeliveryView> findByEvent(UUID eventId, UUID workspaceId) {
        return views("d.event_id = ? and d.workspace_id = ?", eventId, workspaceId);
    }

    private List<DeliveryView> views(String where, Object... args) {
        // Two text-block traps live here, both silent: a text block strips trailing spaces (so
        // "where " + "d.id = ?" becomes "whered.id = ?") and drops the newline right after the
        // opening delimiter (so a following block would start as "...$2order by"). The where
        // keyword sits on its own line and the newline before the order clause is explicit.
        return jdbc.query("""
                        select d.id, d.event_id, d.target_id, t.target_key, d.status, d.attempts,
                               d.attempt_round, d.next_attempt_at, d.last_status_code, d.last_error,
                               d.replay_batch_id, d.created_at, d.completed_at
                        from delivery d join delivery_target t on t.id = d.target_id
                        where
                        """ + where + "\norder by d.created_at", VIEW_MAPPER, args);
    }

    private static final RowMapper<DeliveryView> VIEW_MAPPER = (rs, rowNum) -> new DeliveryView(
            rs.getObject("id", UUID.class),
            rs.getObject("event_id", UUID.class),
            rs.getObject("target_id", UUID.class),
            rs.getString("target_key"),
            rs.getString("status"),
            rs.getInt("attempts"),
            rs.getInt("attempt_round"),
            rs.getTimestamp("next_attempt_at") == null ? null
                    : rs.getTimestamp("next_attempt_at").toInstant(),
            (Integer) rs.getObject("last_status_code"),
            rs.getString("last_error"),
            rs.getObject("replay_batch_id", UUID.class),
            rs.getTimestamp("created_at").toInstant(),
            rs.getTimestamp("completed_at") == null ? null
                    : rs.getTimestamp("completed_at").toInstant());

    private static String truncate(String value) {
        if (value == null) {
            return null;
        }
        return value.length() <= 1000 ? value : value.substring(0, 1000);
    }

    /** What the API shows. Deliberately no URL: the decision snapshot owns that. */
    public record DeliveryView(
            UUID id,
            UUID eventId,
            UUID targetId,
            String targetKey,
            String status,
            int attempts,
            int attemptRound,
            Instant nextAttemptAt,
            Integer lastStatusCode,
            String lastError,
            UUID replayBatchId,
            Instant createdAt,
            Instant completedAt) {
    }
}
