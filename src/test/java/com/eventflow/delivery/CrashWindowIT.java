package com.eventflow.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import com.eventflow.config.EventFlowProperties;
import com.eventflow.observability.IngestMetrics;
import com.eventflow.routing.RouteConsumer;
import com.eventflow.routing.RoutingRuleRepository;
import com.eventflow.routing.RoutingService;
import com.eventflow.support.InboundReceiver;
import com.eventflow.support.IntegrationSupport;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The three windows the fault matrix could not cover with an assertion.
 *
 * <p>Each test breaks the pipeline at a point where the process would have died, and checks what the
 * next owner of the row does. Two of the three outcomes are "a duplicate, on purpose": that is the
 * price of at-least-once, and the delivery id in the headers is what lets a receiver collapse it. The
 * point of writing them down as tests is that the claim stops being "we thought about it".</p>
 *
 * <p>Nothing here kills a JVM. A killed process and a thrown exception differ in what survives, and
 * what survives is the database: every test asserts on rows another process would see, which is the
 * only part of a crash the rest of the system can observe.</p>
 */
@SpringBootTest
class CrashWindowIT extends IntegrationSupport {

    @Autowired
    private DeliveryWorker worker;
    @Autowired
    private DeliveryRepository deliveries;
    @Autowired
    private DeliveryTargetRepository targets;
    @Autowired
    private DeliveryAttemptRepository attempts;
    @Autowired
    private RoutingRuleRepository rules;
    @Autowired
    private RoutingService routing;
    @Autowired
    private RouteConsumer consumer;
    @Autowired
    private TargetSender sender;
    @Autowired
    private EventFlowProperties properties;
    @Autowired
    private IngestMetrics metrics;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private Clock clock;

    private InboundReceiver receiver;
    private UUID workspaceId;
    private UUID sourceId;

    @BeforeEach
    void setUp() throws Exception {
        truncate(jdbc);
        receiver = new InboundReceiver();
        workspaceId = UUID.randomUUID();
        jdbc.update("insert into workspace (id, slug, name) values (?, ?, ?)",
                workspaceId, "cw-" + workspaceId.toString().substring(0, 8), "crash window");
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
    @DisplayName("an event delivered twice to the consumer produces one routing run and one delivery")
    void redeliveryAfterRoutingCommitIsANoOp() throws Exception {
        UUID eventId = prepareEvent(receiver.url(), 3, 2000);
        String envelope = envelope(eventId);
        ConsumerRecord<String, String> record =
                new ConsumerRecord<>("eventflow.events", 0, 0L, eventId.toString(), envelope);

        consumer.onEvent(record);
        // This is the window: the routing transaction committed, the offset did not. Kafka hands the
        // same record to the group again, and the second pass has to change nothing.
        consumer.onEvent(record);

        assertThat(count("select count(*) from routing_run where event_id = ?", eventId)).isEqualTo(1);
        assertThat(count("select count(*) from delivery where event_id = ?", eventId)).isEqualTo(1);
        assertThat(count("select count(*) from route_decision where event_id = ?", eventId)).isEqualTo(1);
    }

    @Test
    @DisplayName("two workers claiming at once dispatch the row once")
    void twoWorkersRaceForTheSameRow() throws Exception {
        UUID deliveryId = prepare(receiver.url(), 3, 5000);

        DeliveryWorker a = newWorker(sender);
        DeliveryWorker b = newWorker(sender);
        ExecutorService race = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Integer>> claims = List.of(
                    race.submit(() -> { start.await(); return a.pollOnce(); }),
                    race.submit(() -> { start.await(); return b.pollOnce(); }));
            start.countDown();

            int dispatched = claims.get(0).get(5, TimeUnit.SECONDS)
                    + claims.get(1).get(5, TimeUnit.SECONDS);

            awaitStatus(deliveryId, "SUCCEEDED", 5000);
            // `for update skip locked` means the loser sees no row rather than the same row: the sum
            // of what the two workers claimed is one, not two.
            assertThat(dispatched).isEqualTo(1);
            assertThat(receiver.totalRequests()).isEqualTo(1);
            assertThat(attempts.findByDelivery(deliveryId)).hasSize(1);
        } finally {
            race.shutdownNow();
            a.shutdown();
            b.shutdown();
        }
    }

    @Test
    @DisplayName("a crash between the 2xx and the write-back repeats the delivery, same delivery id")
    void crashAfterAcceptedBeforeWriteBackRepeats() throws Exception {
        UUID deliveryId = prepare(receiver.url(), 3, 5000);

        AtomicBoolean crashOnce = new AtomicBoolean(true);
        TargetSender crashes =
                (record, target) -> {
                    SendOutcome outcome = sender.send(record, target);
                    if (crashOnce.compareAndSet(true, false)) {
                        // The receiver has already answered 200. Nothing about that answer reached
                        // the database: no attempt row, no status, no attempt counter.
                        throw new IllegalStateException("simulated crash after the 2xx");
                    }
                    return outcome;
                };

        DeliveryWorker doomed = newWorker(crashes);
        try {
            doomed.pollOnce();
            awaitRequests(1, 5000);

            assertThat(status(deliveryId)).isEqualTo("DELIVERING");
            assertThat(attempts.findByDelivery(deliveryId)).isEmpty();
        } finally {
            doomed.shutdown();
        }

        // The lease is what the rest of the system sees after the crash: a row nobody will write
        // back. The next worker may take it over once the lease is over - which is now.
        jdbc.update("update delivery set lease_expires_at = now() - interval '1 second' where id = ?",
                deliveryId);

        worker.pollOnce();
        awaitStatus(deliveryId, "SUCCEEDED", 5000);

        // Two requests, one delivery id. That is at-least-once, stated as a number rather than an
        // adjective, and it is why X-EventFlow-Delivery-Id is in the contract.
        assertThat(receiver.totalRequests()).isEqualTo(2);
        assertThat(receiver.requests())
                .allMatch(r -> deliveryId.toString().equals(r.deliveryId()));
        assertThat(attempts.findByDelivery(deliveryId)).hasSize(1);
    }

    // --- fixtures ---------------------------------------------------------------------------

    private DeliveryWorker newWorker(TargetSender with) {
        return new DeliveryWorker(deliveries, targets, attempts, with, properties, metrics, clock);
    }

    /**
     * Target + rule + accepted event, not routed. The caller decides when routing happens, because
     * the first test is about routing happening twice.
     */
    private UUID prepareEvent(String url, int maxAttempts, int timeoutMs) {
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
        return eventId;
    }

    /** The same fixture, routed once, returning the delivery it produced. */
    private UUID prepare(String url, int maxAttempts, int timeoutMs) {
        UUID eventId = prepareEvent(url, maxAttempts, timeoutMs);
        routing.route(eventId, workspaceId, sourceId, "ci.completed",
                new com.fasterxml.jackson.databind.ObjectMapper()
                        .createObjectNode().put("action", "completed"));
        return jdbc.queryForObject("select id from delivery where event_id = ?", UUID.class, eventId);
    }

    private String envelope(UUID eventId) {
        return "{\"eventId\":\"" + eventId
                + "\",\"workspaceId\":\"" + workspaceId
                + "\",\"sourceId\":\"" + sourceId
                + "\",\"eventType\":\"ci.completed\",\"payload\":{\"action\":\"completed\"}}";
    }

    private int count(String sql, UUID id) {
        Integer n = jdbc.queryForObject(sql, Integer.class, id);
        return n == null ? 0 : n;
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
        throw new AssertionError("delivery " + deliveryId + " is " + status(deliveryId)
                + ", expected " + expected);
    }

    private void awaitRequests(int expected, long timeoutMs) {
        Instant deadline = Instant.now().plusMillis(timeoutMs);
        while (Instant.now().isBefore(deadline)) {
            if (receiver.totalRequests() >= expected) {
                return;
            }
            sleep();
        }
        throw new AssertionError("receiver saw " + receiver.totalRequests()
                + " requests, expected " + expected);
    }

    private static void sleep() {
        try {
            Thread.sleep(50);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
