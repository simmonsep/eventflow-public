package com.eventflow.outbox;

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
 * The outbox store.
 *
 * <p>Two properties matter here and both are enforced by SQL rather than by convention:</p>
 * <ul>
 *   <li>claiming uses {@code for update skip locked}, so two relays never hand each other the same
 *       row and neither blocks on the other;</li>
 *   <li>every write-back carries {@code lease_version}, so a relay whose lease expired while Kafka
 *       was slow updates zero rows instead of overwriting a newer attempt.</li>
 * </ul>
 */
@Repository
public class OutboxRepository {

    private final JdbcTemplate jdbc;
    private final RowMapper<OutboxRecord> mapper = (rs, rowNum) -> new OutboxRecord(
            rs.getObject("id", UUID.class),
            rs.getObject("aggregate_id", UUID.class),
            rs.getString("topic"),
            rs.getString("partition_key"),
            rs.getString("payload"),
            rs.getInt("attempts"),
            rs.getInt("lease_version"));

    public OutboxRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(UUID id, UUID eventId, String topic, String payload) {
        jdbc.update("""
                insert into outbox_record (id, aggregate_type, aggregate_id, topic, partition_key, payload, status)
                values (?, 'EVENT', ?, ?, ?, cast(? as jsonb), 'PENDING')
                """,
                id, eventId, topic, eventId.toString(), payload);
    }

    /** Grants a lease on up to {@code batchSize} due rows and returns them. */
    public List<OutboxRecord> claim(int batchSize, String owner, Duration lease) {
        return jdbc.query("""
                        with claimable as (
                            select id
                            from outbox_record
                            where status = 'PENDING'
                              and next_attempt_at <= now()
                              and (lease_expires_at is null or lease_expires_at <= now())
                            order by next_attempt_at, created_at
                            limit ?
                            for update skip locked
                        )
                        update outbox_record target
                        set lease_owner = ?,
                            lease_expires_at = now() + (?::int * interval '1 millisecond'),
                            lease_version = target.lease_version + 1
                        from claimable
                        where target.id = claimable.id
                        returning target.id, target.aggregate_id, target.topic, target.partition_key,
                                  target.payload::text as payload, target.attempts, target.lease_version
                        """,
                mapper, batchSize, owner, (int) lease.toMillis());
    }

    /** @return false when the lease was no longer ours (another relay took over) */
    public boolean markPublished(UUID id, int leaseVersion) {
        int updated = jdbc.update("""
                update outbox_record
                set status = 'PUBLISHED', published_at = now(), lease_owner = null, lease_expires_at = null,
                    attempts = attempts + 1, last_error = null
                where id = ? and status = 'PENDING' and lease_version = ?
                """, id, leaseVersion);
        return updated == 1;
    }

    /** @return false when the lease was no longer ours */
    public boolean reschedule(UUID id, int leaseVersion, Instant nextAttemptAt, String error) {
        int updated = jdbc.update("""
                update outbox_record
                set attempts = attempts + 1, next_attempt_at = ?, lease_owner = null, lease_expires_at = null,
                    last_error = ?
                where id = ? and status = 'PENDING' and lease_version = ?
                """, Timestamp.from(nextAttemptAt), truncate(error), id, leaseVersion);
        return updated == 1;
    }

    /** Parks a record that exhausted its attempts, so it stops competing with fresh work. */
    public boolean markFailed(UUID id, int leaseVersion, String error) {
        int updated = jdbc.update("""
                update outbox_record
                set status = 'FAILED', attempts = attempts + 1, lease_owner = null, lease_expires_at = null,
                    last_error = ?
                where id = ? and status = 'PENDING' and lease_version = ?
                """, truncate(error), id, leaseVersion);
        return updated == 1;
    }

    public long countPending() {
        Long count = jdbc.queryForObject(
                "select count(*) from outbox_record where status = 'PENDING'", Long.class);
        return count == null ? 0 : count;
    }

    public long countByStatus(String status) {
        Long count = jdbc.queryForObject(
                "select count(*) from outbox_record where status = ?", Long.class, status);
        return count == null ? 0 : count;
    }

    public Optional<Instant> oldestPendingCreatedAt() {
        Instant oldest = jdbc.queryForObject(
                "select min(created_at) from outbox_record where status = 'PENDING'", Instant.class);
        return Optional.ofNullable(oldest);
    }

    public Optional<OutboxRecord> findById(UUID id) {
        List<OutboxRecord> rows = jdbc.query("""
                        select id, aggregate_id, topic, partition_key, payload::text as payload,
                               attempts, lease_version
                        from outbox_record where id = ?
                        """, mapper, id);
        return rows.stream().findFirst();
    }

    public Optional<String> findStatus(UUID id) {
        List<String> rows = jdbc.query("select status from outbox_record where id = ?",
                (rs, rowNum) -> rs.getString(1), id);
        return rows.stream().findFirst();
    }

    private static String truncate(String error) {
        if (error == null) {
            return null;
        }
        return error.length() <= 500 ? error : error.substring(0, 500);
    }
}
