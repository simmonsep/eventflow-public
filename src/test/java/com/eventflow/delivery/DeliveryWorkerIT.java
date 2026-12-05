package com.eventflow.delivery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import com.eventflow.common.Hashes;
import com.eventflow.routing.RoutingRuleRepository;
import com.eventflow.routing.RoutingService;
import com.eventflow.support.InboundReceiver;
import com.eventflow.support.IntegrationSupport;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The delivery worker against a real receiver on loopback.
 *
 * <p>Each test drives {@code pollOnce()} by hand rather than waiting for the scheduler, so the
 * assertion is about the worker's behaviour and not about timing luck. Where a test needs the next
 * attempt to happen, it moves {@code next_attempt_at} into the past instead of sleeping through the
 * real backoff.</p>
 */
@SpringBootTest
class DeliveryWorkerIT extends IntegrationSupport {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    private DeliveryWorker worker;
    @Autowired
    private DeliveryTargetRepository targets;
    @Autowired
    private RoutingRuleRepository rules;
    @Autowired
    private RoutingService routing;
    @Autowired
    private DeliveryAttemptRepository attempts;
    @Autowired
    private DeliveryRetryService retries;
    @Autowired
    private DeliveryRepository deliveries;
    @Autowired
    private JdbcTemplate jdbc;

    private InboundReceiver receiver;
    private UUID workspaceId;
    private UUID sourceId;

    @BeforeEach
    void setUp() throws Exception {
        truncate(jdbc);
        receiver = new InboundReceiver();
        workspaceId = UUID.randomUUID();
        jdbc.update("insert into workspace (id, slug, name) values (?, ?, ?)",
                workspaceId, "it-" + workspaceId.toString().substring(0, 8), "it");
        sourceId = UUID.randomUUID();
        jdbc.update("""
                insert into event_source (id, workspace_id, source_key, name, adapter,
                                          signing_secret_ciphertext)
                values (?, ?, ?, ?, 'GENERIC', 'enc:v1:unused')
                """, sourceId, workspaceId, "src-" + sourceId.toString().substring(0, 8), "it source");
    }

    @AfterEach
    void tearDown() {
        if (receiver != null) {
            receiver.close();
        }
    }

    @Test
    @DisplayName("2xx marks the delivery succeeded, once, with a signed body")
    void successOnTwoHundred() {
        UUID deliveryId = prepare(receiver.url(), 3, 2000);

        worker.pollOnce();

        awaitStatus(deliveryId, "SUCCEEDED", 5000);
        assertThat(receiver.totalRequests()).isEqualTo(1);
        InboundReceiver.Received request = receiver.requests().get(0);
        assertThat(request.deliveryId()).isEqualTo(deliveryId.toString());
        assertThat(request.eventId()).isNotNull();
        assertThat(request.body()).contains("\"deliveryId\"").contains("\"payload\"");
        // The receiver can verify what it got: signature over "timestamp.body" with the target secret.
        String expected = "sha256=" + Hashes.hmacSha256Hex(Hashes.utf8("it-secret"),
                Hashes.utf8(request.timestamp() + "." + request.body()));
        assertThat(request.signature()).isEqualTo(expected);
        assertThat(attempts.findByDelivery(deliveryId)).hasSize(1)
                .allMatch(a -> "SUCCESS".equals(a.outcome()));
        assertThat(jdbc.queryForObject("select attempts from delivery where id = ?", Integer.class,
                deliveryId)).isEqualTo(1);
    }

    @Test
    @DisplayName("500 is retried with a future next attempt, not marked failed")
    void serverErrorIsRetried() {
        UUID deliveryId = prepare(receiver.url(), 5, 2000);
        receiver.respondWith(500);

        worker.pollOnce();

        awaitAttempts(deliveryId, 1, 5000);
        assertThat(status(deliveryId)).isEqualTo("PENDING");
        assertThat(attempts.findByDelivery(deliveryId).get(0).outcome()).isEqualTo("RETRYABLE");
        assertThat(attempts.findByDelivery(deliveryId).get(0).statusCode()).isEqualTo(500);
        Instant next = jdbc.queryForObject("select next_attempt_at from delivery where id = ?",
                java.sql.Timestamp.class, deliveryId).toInstant();
        assertThat(next).isAfter(Instant.now());
    }

    @Test
    @DisplayName("404 is permanent: no retry, and the reason is on the timeline")
    void clientErrorIsPermanent() {
        UUID deliveryId = prepare(receiver.url(), 5, 2000);
        receiver.respondWith(404);

        worker.pollOnce();

        awaitStatus(deliveryId, "FAILED", 5000);
        assertThat(receiver.totalRequests()).isEqualTo(1);
        assertThat(attempts.findByDelivery(deliveryId).get(0).outcome()).isEqualTo("PERMANENT");
        assertThat(jdbc.queryForObject("select last_error from delivery where id = ?", String.class,
                deliveryId)).contains("404");
    }

    @Test
    @DisplayName("429 honours Retry-After instead of the computed backoff")
    void tooManyRequestsHonoursRetryAfter() {
        UUID deliveryId = prepare(receiver.url(), 5, 2000);
        receiver.respondWith(429, "Retry-After", "2");

        worker.pollOnce();

        awaitAttempts(deliveryId, 1, 5000);
        Instant next = jdbc.queryForObject("select next_attempt_at from delivery where id = ?",
                java.sql.Timestamp.class, deliveryId).toInstant();
        // Backoff alone would be well under a second on the first attempt; the header asks for ~2s.
        assertThat(next).isAfter(Instant.now().plusMillis(1500));
    }

    @Test
    @DisplayName("a slow receiver is a timeout, which is retryable")
    void timeoutIsRetryable() {
        receiver.delay(1500);
        UUID deliveryId = prepare(receiver.url(), 5, 300);

        worker.pollOnce();

        awaitAttempts(deliveryId, 1, 6000);
        DeliveryAttemptRepository.Attempt attempt = attempts.findByDelivery(deliveryId).get(0);
        assertThat(attempt.outcome()).isEqualTo("RETRYABLE");
        assertThat(attempt.errorClass()).isEqualTo("TIMEOUT");
        // The attempt row and the status write-back are two statements, in that order: the row
        // that says "this attempt timed out" is written first, and only then does the delivery
        // go back to PENDING with a new attempt time. Reading the status as soon as the row
        // appears reads the window in between, so wait for the state instead of racing it.
        awaitStatus(deliveryId, "PENDING", 6000);
        assertThat(status(deliveryId)).isEqualTo("PENDING");
    }

    @Test
    @DisplayName("the attempt limit is a terminal state, and it stops at exactly that limit")
    void attemptsAreCapped() {
        UUID deliveryId = prepare(receiver.url(), 2, 2000);
        receiver.respondWith(500);

        worker.pollOnce();
        awaitAttempts(deliveryId, 1, 5000);
        assertThat(status(deliveryId)).isEqualTo("PENDING");

        // Skip the backoff instead of sleeping through it.
        jdbc.update("update delivery set next_attempt_at = now() - interval '1 second' where id = ?",
                deliveryId);
        worker.pollOnce();
        awaitStatus(deliveryId, "FAILED", 5000);

        assertThat(attempts.findByDelivery(deliveryId)).hasSize(2);
        assertThat(receiver.totalRequests()).isEqualTo(2);
        assertThat(jdbc.queryForObject("select last_error from delivery where id = ?", String.class,
                deliveryId)).contains("max attempts");
    }

    @Test
    @DisplayName("a disabled target is failed without calling it")
    void disabledTargetIsNotCalled() {
        UUID deliveryId = prepare(receiver.url(), 5, 2000);
        UUID targetId = jdbc.queryForObject("select target_id from delivery where id = ?",
                UUID.class, deliveryId);
        jdbc.update("update delivery_target set enabled = false where id = ?", targetId);

        worker.pollOnce();

        awaitStatus(deliveryId, "FAILED", 5000);
        assertThat(receiver.totalRequests()).isZero();
        assertThat(jdbc.queryForObject("select last_error from delivery where id = ?", String.class,
                deliveryId)).contains("disabled");
    }

    @Test
    @DisplayName("a stalled target does not stop a healthy one")
    void slowTargetDoesNotBlockHealthyTarget() {
        receiver.delay(4000);
        UUID slowDelivery = prepare(receiver.url(), 5, 5000);

        // A second receiver that answers immediately.
        try (InboundReceiver fast = new InboundReceiver()) {
            UUID fastDelivery = prepare(fast.url(), 5, 2000);

            worker.pollOnce();

            // The healthy target completes while the slow one is still in flight.
            awaitStatus(fastDelivery, "SUCCEEDED", 2500);
            assertThat(status(slowDelivery)).isIn("PENDING", "DELIVERING");
            assertThat(fast.totalRequests()).isEqualTo(1);
        } catch (java.io.IOException e) {
            fail("could not start the second receiver", e);
        }
    }

    @Test
    @DisplayName("one wake keeps claiming while it can start work, instead of one batch per tick")
    void oneWakeRunsMoreThanOneRound() {
        // Forty-five deliveries on one target, all due at once. A single batch is twenty, so a
        // worker that claims once per tick leaves the rest waiting for the next tick even though
        // there are free slots and nothing else to do.
        UUID targetId = UUID.randomUUID();
        targets.insert(targetId, workspaceId, "many-" + targetId.toString().substring(0, 8), "receiver",
                "HTTP", receiver.url(), "it-secret", 8, 2000, 5);
        rules.insert(UUID.randomUUID(), workspaceId, "catch all many", 100, null, null, "{}", targetId);
        for (int i = 0; i < 45; i++) {
            UUID eventId = UUID.randomUUID();
            jdbc.update("""
                    insert into accepted_event (id, workspace_id, source_id, external_idempotency_key,
                                                payload_digest, event_type, received_at, raw_payload,
                                                payload_bytes, status)
                    values (?, ?, ?, ?, ?, 'ci.completed', now(), cast(? as jsonb), ?, 'ACCEPTED')
                    """, eventId, workspaceId, sourceId, "many-" + eventId, "digest-" + eventId,
                    "{\"action\":\"completed\"}", 22);
            routing.route(eventId, workspaceId, sourceId, "ci.completed",
                    json("{\"action\":\"completed\"}"));
        }

        // `drain()` is what `poll()` calls once its scheduling guards pass. The suite disables the
        // scheduler, so the mechanism is driven directly - the same way every other test here calls
        // `pollOnce()` instead of waiting for a tick.
        worker.drain();

        // More than one round happened inside that single call: the worker did not go back to sleep
        // while rows it could start were still there.
        assertThat(worker.lastRounds).isGreaterThan(1);

        // Then finish the way the scheduler would. `drain()` stops when a round starts nothing -
        // which is correct, and means the rows left over while every slot was taken wait for the
        // next tick rather than spinning here.
        for (int i = 0; i < 20 && succeeded() < 45; i++) {
            worker.drain();
            sleep();
        }
        awaitCount("select count(*) from delivery where status = 'SUCCEEDED'", 45, 5000);
        assertThat(receiver.totalRequests()).isEqualTo(45);
    }

    private int succeeded() {
        Integer count = jdbc.queryForObject(
                "select count(*) from delivery where status = 'SUCCEEDED'", Integer.class);
        return count == null ? 0 : count;
    }

    @Test
    @DisplayName("a manual retry reopens the same delivery id and starts a new round")
    void manualRetryKeepsTheDeliveryId() {
        UUID deliveryId = prepare(receiver.url(), 1, 2000);
        receiver.respondWith(404);
        worker.pollOnce();
        awaitStatus(deliveryId, "FAILED", 5000);

        assertThat(retries.retry(deliveryId, "alice", "receiver was deployed")).contains(1);
        assertThat(status(deliveryId)).isEqualTo("PENDING");
        // Retrying something that is no longer failed is refused rather than silently accepted.
        assertThat(retries.retry(deliveryId, "alice", "again")).isEmpty();
        // The first round's attempt is still on the timeline.
        assertThat(attempts.findByDelivery(deliveryId)).hasSize(1);
        assertThat(retries.history(deliveryId)).hasSize(1)
                .allMatch(r -> "alice".equals(r.operator()));

        receiver.respondWith(200);
        worker.pollOnce();
        awaitStatus(deliveryId, "SUCCEEDED", 5000);
        // Same delivery id at the receiver on both attempts, which is what lets it deduplicate.
        assertThat(receiver.countFor(deliveryId.toString())).isEqualTo(2);
        assertThat(attempts.findByDelivery(deliveryId)).hasSize(2);
    }

    @Test
    @DisplayName("a worker that died mid-call is taken over once its lease expires")
    void expiredLeaseIsTakenOver() {
        UUID deliveryId = prepare(receiver.url(), 5, 2000);
        // Worker A claims and then dies without writing anything back.
        java.util.List<DeliveryRecord> firstClaim =
                deliveries.claim(10, "worker-dead", java.time.Duration.ofSeconds(30));
        assertThat(firstClaim).hasSize(1);
        int deadVersion = firstClaim.get(0).leaseVersion();

        // The lease runs out (the test moves the clock forward in the row instead of waiting).
        jdbc.update("update delivery set lease_expires_at = now() - interval '1 second' where id = ?",
                deliveryId);

        java.util.List<DeliveryRecord> secondClaim =
                deliveries.claim(10, "worker-alive", java.time.Duration.ofSeconds(30));
        assertThat(secondClaim).hasSize(1);
        int aliveVersion = secondClaim.get(0).leaseVersion();
        assertThat(aliveVersion).isEqualTo(deadVersion + 1);

        // The dead worker's write-back is refused; the live one's is accepted.
        assertThat(deliveries.markSucceeded(deliveryId, deadVersion, 200)).isFalse();
        assertThat(deliveries.markSucceeded(deliveryId, aliveVersion, 200)).isTrue();
        assertThat(status(deliveryId)).isEqualTo("SUCCEEDED");
    }

    // --- fixtures ---------------------------------------------------------------------------

    /** Creates target + rule + event, routes it, and returns the delivery id. */
    private UUID prepare(String url, int maxAttempts, int timeoutMs) {
        UUID targetId = UUID.randomUUID();
        targets.insert(targetId, workspaceId, "t-" + targetId.toString().substring(0, 8), "receiver",
                "HTTP", url, "it-secret", 4, timeoutMs, maxAttempts);
        rules.insert(UUID.randomUUID(), workspaceId, "catch all", 100, null, null, "{}", targetId);
        UUID eventId = UUID.randomUUID();
        jdbc.update("""
                insert into accepted_event (id, workspace_id, source_id, external_idempotency_key,
                                            payload_digest, event_type, received_at, raw_payload,
                                            payload_bytes, status)
                values (?, ?, ?, ?, ?, 'ci.completed', now(), cast(? as jsonb), ?, 'ACCEPTED')
                """, eventId, workspaceId, sourceId, "key-" + eventId, "digest-" + eventId,
                "{\"action\":\"completed\"}", 22);
        routing.route(eventId, workspaceId, sourceId, "ci.completed", json("{\"action\":\"completed\"}"));
        // Scoped to this target: a later rule in the same test would otherwise also match this
        // event, and the fixture would return one row per target instead of the one it created.
        return jdbc.queryForObject(
                "select id from delivery where event_id = ? and target_id = ?",
                UUID.class, eventId, targetId);
    }

    private String status(UUID deliveryId) {
        return jdbc.queryForObject("select status from delivery where id = ?", String.class, deliveryId);
    }

    private void awaitStatus(UUID deliveryId, String expected, long timeoutMs) {
        Instant deadline = Instant.now().plusMillis(timeoutMs);
        while (Instant.now().isBefore(deadline)) {
            if (expected.equals(status(deliveryId))) {
                return;
            }
            sleep();
        }
        fail("delivery " + deliveryId + " did not reach " + expected + ", it is " + status(deliveryId));
    }

    private void awaitCount(String sql, int expected, long timeoutMs) {
        Instant deadline = Instant.now().plusMillis(timeoutMs);
        while (Instant.now().isBefore(deadline)) {
            Integer seen = jdbc.queryForObject(sql, Integer.class);
            if (seen != null && seen >= expected) {
                return;
            }
            sleep();
        }
        fail("expected " + expected + " rows from `" + sql + "`, saw "
                + jdbc.queryForObject(sql, Integer.class));
    }

    private void awaitAttempts(UUID deliveryId, int count, long timeoutMs) {
        Instant deadline = Instant.now().plusMillis(timeoutMs);
        while (Instant.now().isBefore(deadline)) {
            Integer recorded = jdbc.queryForObject(
                    "select count(*) from delivery_attempt where delivery_id = ?", Integer.class, deliveryId);
            if (recorded != null && recorded >= count) {
                return;
            }
            sleep();
        }
        fail("delivery " + deliveryId + " did not record " + count + " attempts in time");
    }

    private static void sleep() {
        try {
            Thread.sleep(50);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static com.fasterxml.jackson.databind.JsonNode json(String raw) {
        try {
            return JSON.readTree(raw);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
