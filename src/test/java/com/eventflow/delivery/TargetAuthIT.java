package com.eventflow.delivery;

import static org.assertj.core.api.Assertions.assertThat;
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
 * A target that has to authenticate to its receiver, which is what any real API requires.
 *
 * <p>Until this phase EventFlow could only <em>sign</em> a delivery. A signature proves to the
 * receiver that the body came from us, but it cannot authorise us to create a resource in someone
 * else's system: GitHub answers 401 to an unauthenticated POST. This test proves the added header
 * arrives, that it does not disturb the signature headers, and that the API refuses names which
 * would.</p>
 *
 * <p>Live pipeline, like {@link com.eventflow.workbench.WorkbenchE2EIT}: the relay, the Kafka
 * listener and the worker all run, because a header that is added but never sent would pass a unit
 * test of the sender and still fail here.</p>
 */
@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class TargetAuthIT extends ContainerSupport {

    private static final String SECRET = "target-auth-source-secret";
    private static final String SOURCE_KEY = "target-auth-source";

    @DynamicPropertySource
    static void livePipeline(DynamicPropertyRegistry registry) {
        registry.add("eventflow.topic", () -> "eventflow.events.target-auth");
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

    private InboundReceiver receiver;
    private UUID workspaceId;
    private String admin;

    @BeforeEach
    void setUp() throws Exception {
        truncate(jdbc);
        receiver = new InboundReceiver();
        workspaceId = UUID.randomUUID();
        sources.insertWorkspace(workspaceId, "demo", "Target auth workspace");
        sources.insert(new EventSource(UUID.randomUUID(), workspaceId, SOURCE_KEY, "Target auth",
                SourceAdapter.GENERIC, SECRET, 300, 168, 1_048_576, true));
        admin = login();
    }

    @AfterEach
    void tearDown() {
        receiver.close();
    }

    @Test
    @DisplayName("a configured auth header reaches the receiver and the signature still verifies")
    void authHeaderIsSent() throws Exception {
        createTarget("""
                {"targetKey":"authed","name":"Authed receiver","url":"%s","timeoutMs":2000,
                 "maxAttempts":2,"authHeaderName":"Authorization","authHeaderValue":"Bearer tkn-123"}
                """.formatted(receiver.url()));
        createRule("all", "ci.failed", "authed");

        UUID eventId = ingest("{\"action\":\"completed\"}", "authed-1");
        await(Duration.ofSeconds(60), "the delivery to succeed",
                () -> deliveries(eventId).stream().anyMatch(d -> "SUCCEEDED".equals(d.get("status"))));

        assertThat(receiver.totalRequests()).isEqualTo(1);
        InboundReceiver.Received request = receiver.requests().get(0);
        assertThat(request.header("Authorization")).isEqualTo("Bearer tkn-123");
        // The signature is still ours: an auth header must not be able to displace it.
        assertThat(request.signature()).startsWith("sha256=");
        assertThat(request.timestamp()).isNotBlank();
        assertThat(request.header("X-EventFlow-Event-Id")).isEqualTo(eventId.toString());
    }

    @Test
    @DisplayName("a target without an auth header sends none")
    void noAuthHeaderWhenNotConfigured() throws Exception {
        createTarget("""
                {"targetKey":"plain","name":"Plain receiver","url":"%s","timeoutMs":2000,"maxAttempts":2}
                """.formatted(receiver.url()));
        createRule("all", "ci.failed", "plain");

        UUID eventId = ingest("{\"action\":\"completed\"}", "plain-1");
        await(Duration.ofSeconds(60), "the delivery to succeed",
                () -> deliveries(eventId).stream().anyMatch(d -> "SUCCEEDED".equals(d.get("status"))));

        assertThat(receiver.totalRequests()).isEqualTo(1);
        assertThat(receiver.requests().get(0).header("Authorization")).isNull();
    }

    @Test
    @DisplayName("the API refuses header names the client owns, and never returns the value")
    void namesAndReads() throws Exception {
        // Overwriting the signature header would turn a verifiable delivery into an unverifiable one.
        for (String name : List.of("X-EventFlow-Signature", "Host", "Content-Length", "have space")) {
            mvc.perform(post("/api/targets").header("Authorization", "Bearer " + admin)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"targetKey":"bad-%s","url":"%s","authHeaderName":"%s",
                                     "authHeaderValue":"x"}
                                    """.formatted(name.replace(" ", "-"), receiver.url(), name)))
                    .andExpect(status().isBadRequest());
        }
        // A name without a value would send an empty header, which reads as "authenticated as nobody".
        mvc.perform(post("/api/targets").header("Authorization", "Bearer " + admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"targetKey":"half","url":"%s","authHeaderName":"Authorization"}
                                """.formatted(receiver.url())))
                .andExpect(status().isBadRequest());

        createTarget("""
                {"targetKey":"listed","name":"Listed","url":"%s","authHeaderName":"X-Api-Key",
                 "authHeaderValue":"secret-value"}
                """.formatted(receiver.url()));

        String list = mvc.perform(get("/api/targets").header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        List<Map<String, Object>> targets = JsonPath.read(list, "$");
        assertThat(targets).hasSize(1);
        assertThat(targets.get(0).get("authHeaderName")).isEqualTo("X-Api-Key");
        // The value is write-only: it is not in the response at all.
        assertThat(list).doesNotContain("secret-value");
        // And the stored column is ciphertext, not the value.
        String stored = jdbc.queryForObject(
                "select auth_header_value_ciphertext from delivery_target where target_key = 'listed'",
                String.class);
        assertThat(stored).startsWith("enc:v1:").doesNotContain("secret-value");
    }

    @Test
    @DisplayName("the default body is the envelope, and bodyMode PAYLOAD sends the payload verbatim")
    void bodyModes() throws Exception {
        createTarget("""
                {"targetKey":"enveloped","name":"Envelope","url":"%s","timeoutMs":2000,"maxAttempts":2}
                """.formatted(receiver.url()));
        createRule("all", "ci.failed", "enveloped");
        String payload = "{\"title\":\"a title\",\"nested\":{\"a\":1}}";
        UUID first = ingest(payload, "mode-1");
        await(Duration.ofSeconds(60), "the enveloped delivery",
                () -> deliveries(first).stream().anyMatch(d -> "SUCCEEDED".equals(d.get("status"))));

        InboundReceiver.Received enveloped = receiver.requests().get(0);
        assertThat(enveloped.body()).contains("\"deliveryId\"").contains("\"payload\"");
        assertThat(enveloped.body()).contains("a title");
        // The payload is embedded as a document, not as a string that has to be parsed twice.
        assertThat(enveloped.body()).doesNotContain("\\\"title\\\"");

        // A real third-party API reads the top level; an envelope around it is a 422.
        createTarget("""
                {"targetKey":"raw","name":"Raw","url":"%s","timeoutMs":2000,"maxAttempts":2,
                 "bodyMode":"PAYLOAD"}
                """.formatted(receiver.url()));
        createRule("raw", "ci.passed", "raw");
        UUID second = ingest(payload, "mode-2", "ci.passed");
        await(Duration.ofSeconds(60), "the raw delivery",
                () -> deliveries(second).stream().anyMatch(d -> "SUCCEEDED".equals(d.get("status"))));

        InboundReceiver.Received raw = receiver.requests().get(1);
        // The payload is stored in a `jsonb` column, so what leaves the server is the same document
        // with Postgres's own key order and spacing - semantically identical, not byte-identical.
        // Comparing documents is therefore the correct assertion; comparing strings would be
        // asserting a property the storage layer does not offer.
        assertThat(com.eventflow.common.Jsons.mapper().readTree(raw.body()))
                .isEqualTo(com.eventflow.common.Jsons.mapper().readTree(payload));
        assertThat(raw.body()).doesNotContain("deliveryId");
        assertThat(raw.signature()).startsWith("sha256=");

        // An unknown mode is a configuration mistake, not something to guess at.
        mvc.perform(post("/api/targets").header("Authorization", "Bearer " + admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"targetKey":"weird","url":"%s","bodyMode":"SOMETIMES"}
                                """.formatted(receiver.url())))
                .andExpect(status().isBadRequest());
    }

    // --- helpers ---------------------------------------------------------------------------

    private void createTarget(String json) throws Exception {
        mvc.perform(post("/api/targets").header("Authorization", "Bearer " + admin)
                        .contentType(MediaType.APPLICATION_JSON).content(json))
                .andExpect(status().isCreated());
    }

    private void createRule(String name, String eventType, String targetKey) throws Exception {
        mvc.perform(post("/api/rules").header("Authorization", "Bearer " + admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"%s","priority":10,"matchEventType":"%s","targetKey":"%s"}
                                """.formatted(name, eventType, targetKey)))
                .andExpect(status().isOk());
    }

    private UUID ingest(String body, String idempotencyKey) throws Exception {
        return ingest(body, idempotencyKey, "ci.failed");
    }

    private UUID ingest(String body, String idempotencyKey, String eventType) throws Exception {
        long now = Instant.now().getEpochSecond();
        String response = mvc.perform(post("/api/v1/ingest/" + SOURCE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-EventFlow-Signature", sign(now, body))
                        .header("X-EventFlow-Idempotency-Key", idempotencyKey)
                        .header("X-EventFlow-Event-Type", eventType)
                        .content(body))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString();
        return UUID.fromString(JsonPath.read(response, "$.eventId"));
    }

    private List<Map<String, Object>> deliveries(UUID eventId) {
        try {
            String detail = mvc.perform(get("/api/events/" + eventId)
                            .header("Authorization", "Bearer " + admin))
                    .andReturn().getResponse().getContentAsString();
            return detail == null || detail.isBlank() ? List.of() : JsonPath.read(detail, "$.deliveries");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private String login() throws Exception {
        String body = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"test-admin\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.token");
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
        throw new AssertionError("timed out after " + timeout + " waiting for " + what);
    }
}
