package com.eventflow.delivery;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Manual retry: an operator, a reason, and the same delivery id.
 *
 * <p>The id does not change on purpose. A receiver that deduplicates on {@code deliveryId} sees the
 * manual retry as the same logical delivery, which is the correct thing — the operator wants the
 * side effect to happen once, not twice. What does change is the round, so the attempts of the
 * previous round stay on the timeline instead of being overwritten.</p>
 */
@Service
public class DeliveryRetryService {

    private final JdbcTemplate jdbc;
    private final DeliveryRepository deliveries;

    public DeliveryRetryService(JdbcTemplate jdbc, DeliveryRepository deliveries) {
        this.jdbc = jdbc;
        this.deliveries = deliveries;
    }

    /**
     * @return the new round, or empty when the delivery is not in a terminal failed state — the
     *         caller turns that into a 409, because "retry" on a pending delivery is a no-op the
     *         operator should see rather than a silent success
     */
    @Transactional
    public Optional<Integer> retry(UUID deliveryId, String operator, String reason) {
        Optional<Integer> round = deliveries.reopenForRetry(deliveryId);
        if (round.isEmpty()) {
            return Optional.empty();
        }
        jdbc.update("""
                insert into delivery_retry (id, delivery_id, round, operator, reason)
                values (?, ?, ?, ?, ?)
                """, UUID.randomUUID(), deliveryId, round.get(),
                operator == null || operator.isBlank() ? "anonymous" : operator, reason);
        return round;
    }

    /**
     * Workspace-scoped retry.
     *
     * <p>The ownership check runs inside the same transaction as the reopen. Checking in the
     * controller and reopening here would leave a window in which the row could be replaced.</p>
     */
    @Transactional
    public Optional<Integer> retry(UUID deliveryId, UUID workspaceId, String operator, String reason) {
        if (!deliveries.existsInWorkspace(deliveryId, workspaceId)) {
            return Optional.empty();
        }
        return retry(deliveryId, operator, reason);
    }

    public List<RetryRecord> history(UUID deliveryId) {
        return jdbc.query("""
                        select round, operator, reason, requested_at
                        from delivery_retry where delivery_id = ?
                        order by requested_at
                        """,
                (rs, rowNum) -> new RetryRecord(
                        rs.getInt("round"),
                        rs.getString("operator"),
                        rs.getString("reason"),
                        rs.getTimestamp("requested_at").toInstant()),
                deliveryId);
    }

    public List<RetryRecord> history(UUID deliveryId, UUID workspaceId) {
        return jdbc.query("""
                        select r.round, r.operator, r.reason, r.requested_at
                        from delivery_retry r join delivery d on d.id = r.delivery_id
                        where r.delivery_id = ? and d.workspace_id = ?
                        order by r.requested_at
                        """,
                (rs, rowNum) -> new RetryRecord(
                        rs.getInt("round"),
                        rs.getString("operator"),
                        rs.getString("reason"),
                        rs.getTimestamp("requested_at").toInstant()),
                deliveryId, workspaceId);
    }

    public record RetryRecord(int round, String operator, String reason, Instant requestedAt) {
    }
}
