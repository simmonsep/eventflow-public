package com.eventflow.workbench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.eventflow.source.EventSource;
import com.eventflow.source.EventSourceRepository;
import com.eventflow.source.SourceAdapter;
import com.eventflow.support.ContainerSupport;
import com.eventflow.support.InboundReceiver;
import com.jayway.jsonpath.JsonPath;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The full path, with nothing driven by hand: webhook → Postgres + outbox → Kafka → routing →
 * delivery → two receivers → failure → operator retry → replay, all through the management API.
 *
 * <p>This is the Phase C exit criterion. The Phase B tests stop the schedulers and call
 * {@code relayOnce()} / {@code pollOnce()} themselves, which is the right way to test exact states;
 * it is the wrong way to prove the pieces are wired together. Here the relay, the Kafka listener and
 * the delivery worker are all live, and every assertion is made through an HTTP endpoint a user
 * would actually call.</p>
 *
 * <p>Two receivers, because one is not enough to tell "the delivery failed" from "the whole pipeline
 * failed": the healthy one must keep succeeding while the failing one exhausts its attempts.</p>
 */
@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class WorkbenchE2EIT extends ContainerSupport {

    private static final String SECRET = "e2e-source-secret";
    private static final String SOURCE_KEY = "e2e-source";

    /**
     * The difference from {@link com.eventflow.support.IntegrationSupport}: these three are on.
     *
     * <p>{@code @DirtiesContext} closes this context when the class finishes. Without it the cached
     * context would keep a live relay and worker running for the rest of the suite, publishing
     * outbox rows belonging to tests that expect them to stay pending.</p>
     */
    @DynamicPropertySource
    static void livePipeline(DynamicPropertyRegistry registry) {
        registry.add("eventflow.topic", () -> "eventflow.events.e2e");
        registry.add("eventflow.outbox.relay-enabled", () -> "true");
        registry.add("eventflow.outbox.poll-interval", () -> "100ms");
        registry.add("eventflow.routing.consumer-enabled", () -> "true");
        registry.add("eventflow.delivery.worker-enabled", () -> "true");
        registry.add("eventflow.delivery.poll-interval", () -> "100ms");
        registry.add("eventflow.delivery.batch-size", () -> "10");
    }

    @Autowired
    private MockMvc mvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private EventSourceRepository sources;
    @Autowired
    private com.eventflow.security.JwtService jwt;

    private InboundReceiver healthy;
    private InboundReceiver flaky;
    private UUID workspaceId;
    private String admin;
    private String viewer;

    @BeforeEach
    void setUp() throws Exception {
        truncate(jdbc);
        healthy = new InboundReceiver();
        flaky = new InboundReceiver();
        // The flaky receiver fails until the operator is told it recovered.
        flaky.respondWith(500);

        workspaceId = UUID.randomUUID();
        sources.insertWorkspace(workspaceId, "demo", "EventFlow demo workspace");
        sources.insert(new EventSource(UUID.randomUUID(), workspaceId, SOURCE_KEY, "E2E source",
                SourceAdapter.GENERIC, SECRET, 300, 168, 1_048_576, true));

        admin = login("admin", "test-admin");
        viewer = login("viewer", "test-viewer");
    }

    @AfterEach
    void tearDown() {
        healthy.close();
        flaky.close();
    }

    @Test
    @DisplayName("one event reaches two receivers, fails once, is retried and replayed through the API")
    void fullPath() throws Exception {
        createTarget("healthy", "Healthy receiver", healthy.url(), 2);
        createTarget("flaky", "Flaky receiver", flaky.url(), 2);
        createRule("all ci events", 10, "ci.*", "healthy");
        createRule("failures only", 20, "ci.failed", "flaky");

        String body = "{\"action\":\"completed\",\"run\":{\"id\":\"run-1\"}}";
        String ingestResponse = ingest(body, "e2e-delivery-1", "ci.failed");
        UUID eventId = UUID.fromString(JsonPath.read(ingestResponse, "$.eventId"));
        assertThat(JsonPath.<String>read(ingestResponse, "$.status")).isEqualTo("ACCEPTED");

        // The consumer and the worker are live; nothing in this test calls route() or pollOnce().
        await(Duration.ofSeconds(60), "two deliveries to reach their terminal states", () -> {
            String detail = eventDetail(eventId, admin);
            if (detail == null || detail.isBlank()) {
                return false;
            }
            List<Map<String, Object>> deliveries = JsonPath.read(detail, "$.deliveries");
            long succeeded = deliveries.stream()
                    .filter(d -> "SUCCEEDED".equals(d.get("status"))).count();
            long failed = deliveries.stream()
                    .filter(d -> "FAILED".equals(d.get("status"))).count();
            return deliveries.size() == 2 && succeeded == 1 && failed == 1;
        });

        String detail = eventDetail(eventId, admin);
        assertThat(JsonPath.<Integer>read(detail, "$.routingRun.matchedCount")).isEqualTo(2);
        assertThat(JsonPath.<Integer>read(detail, "$.routingRun.rulesEvaluated")).isEqualTo(2);

        List<Map<String, Object>> decisions = JsonPath.read(detail, "$.decisions");
        assertThat(decisions).hasSize(2);
        assertThat(decisions).extracting(d -> d.get("targetKey"))
                .containsExactlyInAnyOrder("healthy", "flaky");
        // The decision keeps the rule version and the URL it used, not whatever the rule says now.
        assertThat(decisions).allSatisfy(d -> {
            assertThat((Integer) d.get("ruleVersion")).isGreaterThanOrEqualTo(1);
            assertThat((String) d.get("targetUrl")).startsWith("http://127.0.0.1:");
        });

        List<Map<String, Object>> deliveries = JsonPath.read(detail, "$.deliveries");
        Map<String, Object> failed = deliveries.stream()
                .filter(d -> "FAILED".equals(d.get("status"))).findFirst().orElseThrow();
        Map<String, Object> succeeded = deliveries.stream()
                .filter(d -> "SUCCEEDED".equals(d.get("status"))).findFirst().orElseThrow();
        assertThat((Integer) failed.get("lastStatusCode")).isEqualTo(500);
        assertThat((String) failed.get("lastError")).contains("500");
        assertThat((Integer) succeeded.get("lastStatusCode")).isEqualTo(200);

        UUID failedDeliveryId = UUID.fromString((String) failed.get("id"));

        // The timeline the user sees: two attempts on the failed delivery, both 500.
        Map<String, List<Map<String, Object>>> attempts = JsonPath.read(detail, "$.attempts");
        List<Map<String, Object>> failedAttempts = attempts.get(failedDeliveryId.toString());
        assertThat(failedAttempts).hasSize(2);
        assertThat(failedAttempts).allSatisfy(a -> {
            assertThat((Integer) a.get("statusCode")).isEqualTo(500);
            assertThat((String) a.get("outcome")).isEqualTo("RETRYABLE");
        });

        // The inbox the operator actually opens, not just the detail page.
        String inbox = mvc.perform(get("/api/events").header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        List<Map<String, Object>> rows = JsonPath.read(inbox, "$.events");
        assertThat(rows).hasSize(1);
        assertThat((Integer) rows.get(0).get("deliveries")).isEqualTo(2);
        assertThat((Integer) rows.get(0).get("failed")).isEqualTo(1);
        assertThat((Integer) rows.get(0).get("succeeded")).isEqualTo(1);

        // Permission boundary, against the real filter: no token, and a token that may only read.
        mvc.perform(get("/api/events")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/deliveries/" + failedDeliveryId + "/retry")
                        .header("Authorization", "Bearer " + viewer)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"nope\"}"))
                .andExpect(status().isForbidden());

        // Cross-workspace: the same event id under another workspace's token is simply not there.
        String otherAdmin = foreignWorkspaceToken();
        mvc.perform(get("/api/events/" + eventId).header("Authorization", "Bearer " + otherAdmin))
                .andExpect(status().isNotFound());

        // The receiver recovers; the operator retries the failed delivery.
        flaky.respondWith(200);
        String retry = mvc.perform(post("/api/deliveries/" + failedDeliveryId + "/retry")
                        .header("Authorization", "Bearer " + admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"receiver recovered\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(JsonPath.<Integer>read(retry, "$.round")).isEqualTo(1);
        assertThat(JsonPath.<Boolean>read(retry, "$.deliveryIdUnchanged")).isTrue();

        await(Duration.ofSeconds(30), "the retried delivery to succeed", () -> {
            String now = eventDetail(eventId, admin);
            List<Map<String, Object>> rowsNow = JsonPath.read(now, "$.deliveries");
            return rowsNow.stream().anyMatch(d -> failedDeliveryId.toString().equals(d.get("id"))
                    && "SUCCEEDED".equals(d.get("status")));
        });

        // Same delivery id on every attempt: that is what the receiver deduplicates on.
        assertThat(flaky.countFor(failedDeliveryId.toString())).isEqualTo(3);
        assertThat(flaky.requests()).allSatisfy(r ->
                assertThat(r.deliveryId()).isEqualTo(failedDeliveryId.toString()));

        String afterRetry = eventDetail(eventId, admin);
        List<Integer> retryHistory = JsonPath.read(afterRetry,
                "$.deliveries[?(@.id == '" + failedDeliveryId + "')].attemptRound");
        assertThat(retryHistory).isNotEmpty();
        assertThat(retryHistory.get(0)).isEqualTo(1);

        // Replay: preview first, then a confirmed batch with a key so a double click is harmless.
        String preview = mvc.perform(get("/api/events/" + eventId + "/replay-preview")
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(JsonPath.<Integer>read(preview, "$.targets")).isEqualTo(2);

        String firstReplay = replay(eventId, "replay-key-1");
        String secondReplay = replay(eventId, "replay-key-1");
        assertThat(JsonPath.<String>read(firstReplay, "$.batchId"))
                .isEqualTo(JsonPath.<String>read(secondReplay, "$.batchId"));
        assertThat(JsonPath.<Integer>read(firstReplay, "$.deliveryCount")).isEqualTo(2);

        String afterReplay = eventDetail(eventId, admin);
        assertThat(JsonPath.<List<?>>read(afterReplay, "$.deliveries")).hasSize(4);
        // The original rows are untouched: a replay adds deliveries, it does not rewrite history.
        assertThat(JsonPath.<List<Map<String, Object>>>read(afterReplay, "$.deliveries").stream()
                .filter(d -> d.get("replayBatchId") == null).count()).isEqualTo(2);

        // And the dashboard agrees.
        String overview = mvc.perform(get("/api/overview").header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(JsonPath.<Integer>read(overview, "$.stats.accepted24h")).isEqualTo(1);
        assertThat(JsonPath.<Integer>read(overview, "$.stats.targets")).isEqualTo(2);
        assertThat(JsonPath.<Integer>read(overview, "$.stats.rules")).isEqualTo(2);
    }

    @Test
    @DisplayName("a bad signature is refused before anything is written")
    void badSignatureIsRefused() throws Exception {
        String body = "{\"action\":\"completed\"}";
        long now = Instant.now().getEpochSecond();
        String wrong = "t=" + now + ",v1=" + "00".repeat(32);
        mvc.perform(post("/api/v1/ingest/" + SOURCE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-EventFlow-Signature", wrong)
                        .header("X-EventFlow-Idempotency-Key", "bad-1")
                        .header("X-EventFlow-Event-Type", "ci.failed")
                        .content(body))
                .andExpect(status().isUnauthorized());
        assertThat(jdbc.queryForObject("select count(*) from accepted_event", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from outbox_record", Integer.class)).isZero();
    }

    // --- helpers ---------------------------------------------------------------------------

    private void createTarget(String key, String name, String url, int maxAttempts) throws Exception {
        mvc.perform(post("/api/targets").header("Authorization", "Bearer " + admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"targetKey":"%s","name":"%s","url":"%s","timeoutMs":2000,"maxAttempts":%d}
                                """.formatted(key, name, url, maxAttempts)))
                .andExpect(status().isCreated());
    }

    private void createRule(String name, int priority, String eventType, String targetKey)
            throws Exception {
        mvc.perform(post("/api/rules").header("Authorization", "Bearer " + admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"%s","priority":%d,"matchEventType":"%s","targetKey":"%s"}
                                """.formatted(name, priority, eventType, targetKey)))
                .andExpect(status().isOk());
    }

    private String ingest(String body, String idempotencyKey, String eventType) throws Exception {
        long now = Instant.now().getEpochSecond();
        return mvc.perform(post("/api/v1/ingest/" + SOURCE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-EventFlow-Signature", sign(now, body))
                        .header("X-EventFlow-Idempotency-Key", idempotencyKey)
                        .header("X-EventFlow-Event-Type", eventType)
                        .content(body))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString();
    }

    private String eventDetail(UUID eventId, String token) {
        try {
            return mvc.perform(get("/api/events/" + eventId)
                            .header("Authorization", "Bearer " + token))
                    .andReturn().getResponse().getContentAsString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private String replay(UUID eventId, String key) throws Exception {
        return mvc.perform(post("/api/events/" + eventId + "/replay")
                        .header("Authorization", "Bearer " + admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"verify replay\",\"idempotencyKey\":\"" + key + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
    }

    private String login(String username, String password) throws Exception {
        String body = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.token");
    }

    /** A second workspace with one event, to prove the boundary is enforced and not just declared. */
    private String foreignWorkspaceToken() {
        UUID other = UUID.randomUUID();
        sources.insertWorkspace(other, "other-" + other.toString().substring(0, 8), "Other");
        String key = "other-" + other.toString().substring(0, 8);
        sources.insert(new EventSource(UUID.randomUUID(), other, key, "Other",
                SourceAdapter.GENERIC, "other-secret", 300, 168, 1_048_576, true));
        UUID source = sources.findByKey(key).orElseThrow().id();
        jdbc.update("""
                insert into accepted_event (id, workspace_id, source_id, external_idempotency_key,
                                            payload_digest, event_type, received_at, raw_payload,
                                            payload_bytes)
                values (?, ?, ?, 'k', 'd', 'ci.failed', now(), '{}'::jsonb, 2)
                """, UUID.randomUUID(), other, source);
        return jwt.issue("other", other, "ADMIN");
    }

    private static String sign(long epochSeconds, String body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] material = (epochSeconds + "." + body).getBytes(StandardCharsets.UTF_8);
        return "t=" + epochSeconds + ",v1=" + HexFormat.of().formatHex(mac.doFinal(material));
    }

    private static void await(Duration timeout, String what, BooleanSupplier condition)
            throws InterruptedException {
        Instant deadline = Instant.now().plus(timeout);
        while (Instant.now().isBefore(deadline)) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(100);
        }
        fail("timed out after " + timeout + " waiting for " + what);
    }
}
