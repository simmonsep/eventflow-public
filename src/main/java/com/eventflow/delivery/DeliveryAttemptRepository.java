package com.eventflow.delivery;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/** One row per HTTP attempt. This is what the timeline is built from. */
@Repository
public class DeliveryAttemptRepository {

    private final JdbcTemplate jdbc;
    private final RowMapper<Attempt> mapper = (rs, rowNum) -> new Attempt(
            rs.getObject("id", UUID.class),
            rs.getInt("round"),
            rs.getInt("attempt_no"),
            rs.getTimestamp("started_at").toInstant(),
            rs.getTimestamp("finished_at") == null ? null : rs.getTimestamp("finished_at").toInstant(),
            rs.getString("outcome"),
            (Integer) rs.getObject("status_code"),
            rs.getString("error_class"),
            rs.getString("error_detail"),
            (Integer) rs.getObject("duration_ms"));

    public DeliveryAttemptRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Records one attempt.
     *
     * <p>The attempt number is derived from a snapshot of {@code delivery.attempts} taken when the
     * delivery was claimed. A delivery whose lease expired while its worker was still waiting for
     * a slow receiver can be claimed again, and the second claim sees the same value, so two
     * workers can compute the same number - and the unique key on
     * {@code (delivery_id, round, attempt_no)} refuses the second row.
     *
     * <p>That refusal is not a delivery outcome, and letting it escape is not an option: it
     * surfaced as a {@link org.springframework.dao.DuplicateKeyException}, the worker that hit it
     * recorded no outcome at all, and the delivery was left in DELIVERING with a hole in its
     * timeline. So the number is resolved against the database instead of against the snapshot:
     * the highest number already recorded for this delivery and round, plus one. The attempt is
     * recorded either way - a delivery is not worth losing a row of its timeline over.</p>
     */
    public void insert(UUID deliveryId, int round, int attemptNo, Instant startedAt, Instant finishedAt,
                       String outcome, Integer statusCode, String errorClass, String detail,
                       int durationMs) {
        try {
            writeAttempt(deliveryId, round, attemptNo, startedAt, finishedAt, outcome, statusCode,
                    errorClass, detail, durationMs);
        } catch (org.springframework.dao.DuplicateKeyException e) {
            // Another worker took this number between the snapshot and the write. The next free
            // number is used instead, and the attempt is recorded under it.
            int next = nextAttemptNo(deliveryId, round) + 1;
            writeAttempt(deliveryId, round, next, startedAt, finishedAt, outcome, statusCode,
                    errorClass, detail, durationMs);
        }
    }

    /** The highest attempt number already recorded for this delivery and round, or 0. */
    private int nextAttemptNo(UUID deliveryId, int round) {
        Integer highest = jdbc.queryForObject(
                "select coalesce(max(attempt_no), 0) from delivery_attempt where delivery_id = ? and round = ?",
                Integer.class, deliveryId, round);
        return highest == null ? 0 : highest;
    }

    /** Writes one attempt row. */
    private void writeAttempt(UUID deliveryId, int round, int attemptNo, Instant startedAt,
                              Instant finishedAt, String outcome, Integer statusCode, String errorClass,
                              String detail, int durationMs) {
        jdbc.update("""
                insert into delivery_attempt (id, delivery_id, round, attempt_no, started_at,
                                              finished_at, outcome, status_code, error_class,
                                              error_detail, duration_ms)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                UUID.randomUUID(), deliveryId, round, attemptNo, java.sql.Timestamp.from(startedAt),
                java.sql.Timestamp.from(finishedAt), outcome, statusCode, errorClass,
                truncate(detail), durationMs);
    }

    public List<Attempt> findByDelivery(UUID deliveryId) {
        return jdbc.query("""
                select id, round, attempt_no, started_at, finished_at, outcome, status_code,
                       error_class, error_detail, duration_ms
                from delivery_attempt where delivery_id = ?
                order by round, attempt_no
                """, mapper, deliveryId);
    }

    private static String truncate(String value) {
        if (value == null) {
            return null;
        }
        return value.length() <= 1000 ? value : value.substring(0, 1000) + "...";
    }

    public record Attempt(
            UUID id,
            int round,
            int attemptNo,
            Instant startedAt,
            Instant finishedAt,
            String outcome,
            Integer statusCode,
            String errorClass,
            String detail,
            Integer durationMs) {
    }
}
