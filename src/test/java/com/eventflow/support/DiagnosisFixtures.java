package com.eventflow.support;

import com.eventflow.source.EventSourceRepository;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Rows the diagnosis tests need, written directly.
 *
 * <p>Deliberately not the real pipeline: a diagnosis test is about what the report says about a
 * delivery, so the delivery has to be in an exact state — three attempts, last one a 500, one round —
 * and producing that state through the worker would mean waiting for backoff to agree with the test.
 * These helpers write the same shapes the pipeline writes, including the routing run and the decision
 * the report cites.</p>
 *
 * <p>Nothing here touches a secret: the dummy ciphertext is only ever read by the delivery worker,
 * which these tests do not run.</p>
 */
public final class DiagnosisFixtures {

    private DiagnosisFixtures() {
    }

    public static UUID event(JdbcTemplate jdbc, EventSourceRepository sources, UUID workspaceId,
                             String sourceKey, String eventType, String payloadJson) {
        UUID sourceId = sources.findByKey(sourceKey).orElseThrow().id();
        UUID id = UUID.randomUUID();
        jdbc.update("""
                insert into accepted_event (id, workspace_id, source_id, external_idempotency_key,
                                            payload_digest, event_type, received_at, raw_payload,
                                            payload_bytes)
                values (?, ?, ?, ?, ?, ?, now(), ?::jsonb, ?)
                """, id, workspaceId, sourceId, "k-" + id, "d-" + id, eventType, payloadJson,
                payloadJson.length());
        return id;
    }

    public static UUID target(JdbcTemplate jdbc, UUID workspaceId, String targetKey) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                insert into delivery_target (id, workspace_id, target_key, name, url,
                                             signing_secret_ciphertext, enabled)
                values (?, ?, ?, ?, ?, 'enc:v1:unused-by-these-tests', true)
                """, id, workspaceId, targetKey, targetKey,
                "http://127.0.0.1:1/" + targetKey);
        return id;
    }

    public static UUID rule(JdbcTemplate jdbc, UUID workspaceId, UUID targetId, String eventType) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                insert into routing_rule (id, workspace_id, name, priority, enabled, match_event_type,
                                          target_id, version)
                values (?, ?, ?, 100, true, ?, ?, 3)
                """, id, workspaceId, "rule for " + targetId, eventType, targetId);
        return id;
    }

    /** "This event was routed", including the case where nothing matched. */
    public static void routingRun(JdbcTemplate jdbc, UUID eventId, int evaluated, int matched) {
        jdbc.update("""
                insert into routing_run (event_id, rules_evaluated, matched_count)
                values (?, ?, ?)
                """, eventId, evaluated, matched);
    }

    public static UUID decision(JdbcTemplate jdbc, UUID workspaceId, UUID eventId, UUID ruleId,
                                UUID targetId, String url) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                insert into route_decision (id, workspace_id, event_id, rule_id, rule_version,
                                            target_id, target_url_snapshot, reason)
                values (?, ?, ?, ?, 3, ?, ?, 'matched')
                """, id, workspaceId, eventId, ruleId, targetId, url);
        return id;
    }

    public static UUID delivery(JdbcTemplate jdbc, UUID workspaceId, UUID eventId, UUID targetId,
                                UUID decisionId, String status, int attempts, Integer statusCode,
                                String lastError, int round) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                insert into delivery (id, workspace_id, event_id, target_id, route_decision_id,
                                      status, attempts, last_status_code, last_error, attempt_round,
                                      next_attempt_at, completed_at)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, now(),
                        case when ? in ('SUCCEEDED', 'FAILED') then now() else null end)
                """, id, workspaceId, eventId, targetId, decisionId, status, attempts, statusCode,
                lastError, round, status);
        return id;
    }

    public static UUID attempt(JdbcTemplate jdbc, UUID deliveryId, int round, int attemptNo,
                               String outcome, Integer statusCode, String errorClass, int durationMs) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                insert into delivery_attempt (id, delivery_id, round, attempt_no, started_at,
                                              finished_at, outcome, status_code, error_class,
                                              duration_ms)
                values (?, ?, ?, ?, now() - interval '1 minute', now(), ?, ?, ?, ?)
                """, id, deliveryId, round, attemptNo, outcome, statusCode, errorClass, durationMs);
        return id;
    }
}
