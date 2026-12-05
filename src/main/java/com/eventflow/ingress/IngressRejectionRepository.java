package com.eventflow.ingress;

import java.time.Instant;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Records authenticated-but-refused requests. Kept separate from accepted events so an operator can
 * answer "is somebody reusing keys with a different body?" without filtering accepted traffic.
 */
@Repository
public class IngressRejectionRepository {

    private final JdbcTemplate jdbc;

    public IngressRejectionRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void recordDigestConflict(UUID workspaceId, UUID sourceId, String idempotencyKey,
                                     String offeredDigest, UUID existingEventId, Instant receivedAt) {
        jdbc.update("""
                insert into ingress_rejection (id, workspace_id, source_id, external_idempotency_key,
                                               reason, detail, offered_digest, existing_event_id, received_at)
                values (?, ?, ?, ?, 'IDEMPOTENCY_DIGEST_MISMATCH', ?, ?, ?, ?)
                """,
                UUID.randomUUID(), workspaceId, sourceId, idempotencyKey,
                "Same idempotency key was already accepted with a different payload digest",
                offeredDigest, existingEventId, java.sql.Timestamp.from(receivedAt));
    }

    public long count() {
        Long count = jdbc.queryForObject("select count(*) from ingress_rejection", Long.class);
        return count == null ? 0 : count;
    }
}
