package com.eventflow.ingress;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.eventflow.common.Hashes;
import com.eventflow.source.EventSource;
import com.eventflow.source.EventSourceRepository;
import com.eventflow.source.SourceAdapter;
import com.eventflow.support.IntegrationSupport;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * The ingest contract against a real PostgreSQL: what the caller sees, and what the database holds
 * afterwards. Every assertion is about the pair, because a status code that does not match the rows
 * is exactly the bug this phase is about.
 */
@SpringBootTest
@AutoConfigureMockMvc
class IngressContractIT extends IntegrationSupport {

    private static final String SECRET = "it-secret";
    private static final String SOURCE_KEY = "it-generic";
    private static final byte[] BODY =
            "{\"action\":\"completed\",\"runId\":\"run-1\"}".getBytes(StandardCharsets.UTF_8);

    @Autowired
    private MockMvc mvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private EventSourceRepository sources;
    @Autowired
    private IngestService ingestService;

    private UUID sourceId;

    @BeforeEach
    void reset() {
        truncate(jdbc);
        UUID workspaceId = UUID.randomUUID();
        sources.insertWorkspace(workspaceId, "it", "Integration test workspace");
        sourceId = UUID.randomUUID();
        sources.insert(new EventSource(sourceId, workspaceId, SOURCE_KEY, "IT source",
                SourceAdapter.GENERIC, SECRET, 300, 168, 1048576, true));
    }

    private static String signature(byte[] body, Instant at) {
        String timestamp = String.valueOf(at.getEpochSecond());
        byte[] head = (timestamp + ".").getBytes(StandardCharsets.UTF_8);
        byte[] joined = new byte[head.length + body.length];
        System.arraycopy(head, 0, joined, 0, head.length);
        System.arraycopy(body, 0, joined, head.length, body.length);
        return "t=" + timestamp + ",v1=" + Hashes.hmacSha256Hex(Hashes.utf8(SECRET), joined);
    }

    private MvcResult send(String key, byte[] body, String signature, String eventType) throws Exception {
        return mvc.perform(post("/api/v1/ingest/" + SOURCE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body)
                        .header(IngressHeaders.SIGNATURE, signature)
                        .header(IngressHeaders.IDEMPOTENCY_KEY, key)
                        .header(IngressHeaders.EVENT_TYPE, eventType))
                .andReturn();
    }

    private long count(String table) {
        Long value = jdbc.queryForObject("select count(*) from " + table, Long.class);
        return value == null ? 0 : value;
    }

    @Test
    @DisplayName("202 means the event and its outbox row are committed")
    void acceptsAndCommitsBothRows() throws Exception {
        String signature = signature(BODY, Instant.now());

        mvc.perform(post("/api/v1/ingest/" + SOURCE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(BODY)
                        .header(IngressHeaders.SIGNATURE, signature)
                        .header(IngressHeaders.IDEMPOTENCY_KEY, "delivery-1")
                        .header(IngressHeaders.EVENT_TYPE, "ci.completed"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("ACCEPTED"))
                .andExpect(jsonPath("$.eventId").isNotEmpty());

        assertThat(count("accepted_event")).isEqualTo(1);
        assertThat(count("outbox_record")).isEqualTo(1);
        assertThat(jdbc.queryForObject("select status from outbox_record", String.class)).isEqualTo("PENDING");
    }

    @Test
    @DisplayName("the same key and the same bytes return the original event and write nothing")
    void duplicateDeliveryReturnsOriginalEvent() throws Exception {
        String signature = signature(BODY, Instant.now());
        MvcResult first = send("delivery-1", BODY, signature, "ci.completed");
        assertThat(first.getResponse().getStatus()).isEqualTo(202);
        UUID firstId = jdbc.queryForObject("select id from accepted_event", UUID.class);

        // Retry exactly as a sender would: same key, same bytes, fresh signature (a new timestamp).
        MvcResult second = send("delivery-1", BODY, signature(BODY, Instant.now()), "ci.completed");

        assertThat(second.getResponse().getStatus()).isEqualTo(200);
        assertThat(second.getResponse().getContentAsString()).contains("\"status\":\"DUPLICATE\"");
        assertThat(second.getResponse().getContentAsString()).contains(firstId.toString());
        assertThat(count("accepted_event")).isEqualTo(1);
        assertThat(count("outbox_record")).isEqualTo(1);
    }

    @Test
    @DisplayName("the same key with different bytes is a 409 and leaves one event, plus a diagnostic row")
    void sameKeyDifferentBodyConflicts() throws Exception {
        send("delivery-1", BODY, signature(BODY, Instant.now()), "ci.completed");

        byte[] other = "{\"action\":\"failed\",\"runId\":\"run-1\"}".getBytes(StandardCharsets.UTF_8);
        MvcResult conflict = send("delivery-1", other, signature(other, Instant.now()), "ci.completed");

        assertThat(conflict.getResponse().getStatus()).isEqualTo(409);
        assertThat(conflict.getResponse().getContentAsString()).contains("idempotency_digest_mismatch");
        assertThat(count("accepted_event")).isEqualTo(1);
        assertThat(count("outbox_record")).isEqualTo(1);
        assertThat(count("ingress_rejection")).isEqualTo(1);
    }

    @Test
    @DisplayName("a bad signature writes nothing at all")
    void badSignatureLeavesNoRows() throws Exception {
        MvcResult rejected = send("delivery-1", BODY, "t=" + Instant.now().getEpochSecond() + ",v1=deadbeef",
                "ci.completed");

        assertThat(rejected.getResponse().getStatus()).isEqualTo(401);
        assertThat(rejected.getResponse().getContentAsString()).contains("signature_mismatch");
        assertThat(count("accepted_event")).isZero();
        assertThat(count("outbox_record")).isZero();
    }

    @Test
    @DisplayName("a payload that is not JSON is refused before it becomes an event")
    void nonJsonPayloadIsRefused() throws Exception {
        byte[] notJson = "this is not json".getBytes(StandardCharsets.UTF_8);
        MvcResult rejected = send("delivery-1", notJson, signature(notJson, Instant.now()), "ci.completed");

        assertThat(rejected.getResponse().getStatus()).isEqualTo(400);
        assertThat(rejected.getResponse().getContentAsString()).contains("invalid_payload");
        assertThat(count("accepted_event")).isZero();
    }

    @Test
    @DisplayName("a missing idempotency key is refused, because duplicates would be undetectable")
    void missingIdempotencyKeyIsRefused() throws Exception {
        MvcResult rejected = mvc.perform(post("/api/v1/ingest/" + SOURCE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(BODY)
                        .header(IngressHeaders.SIGNATURE, signature(BODY, Instant.now()))
                        .header(IngressHeaders.EVENT_TYPE, "ci.completed"))
                .andReturn();

        assertThat(rejected.getResponse().getStatus()).isEqualTo(400);
        assertThat(rejected.getResponse().getContentAsString()).contains("missing_idempotency_key");
    }

    @Test
    @DisplayName("a payload over the source limit is refused with 413")
    void oversizedPayloadIsRefused() throws Exception {
        sources.insert(new EventSource(UUID.randomUUID(), workspaceOf(SOURCE_KEY), "it-small", "Small",
                SourceAdapter.GENERIC, SECRET, 300, 168, 16, true));

        String signature = signature(BODY, Instant.now());
        MvcResult rejected = mvc.perform(post("/api/v1/ingest/it-small")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(BODY)
                        .header(IngressHeaders.SIGNATURE, signature)
                        .header(IngressHeaders.IDEMPOTENCY_KEY, "delivery-1")
                        .header(IngressHeaders.EVENT_TYPE, "ci.completed"))
                .andReturn();

        assertThat(rejected.getResponse().getStatus()).isEqualTo(413);
        assertThat(count("accepted_event")).isZero();
    }

    @Test
    @DisplayName("concurrent identical deliveries produce exactly one event and one outbox row")
    void concurrentDuplicatesCollapseToOneEvent() throws Exception {
        byte[] body = "{\"action\":\"completed\",\"runId\":\"race\"}".getBytes(StandardCharsets.UTF_8);
        String signature = signature(body, Instant.now());

        // Four at once, which is what a sender's own retry policy produces: one wins the insert and
        // the rest must be told they are duplicates. A 409 here would be the race escaping into the
        // caller's retry logic, so the statuses are asserted exactly rather than "one of these".
        ExecutorService pool = Executors.newFixedThreadPool(4);
        List<Integer> statuses = new ArrayList<>();
        List<String> eventIds = new ArrayList<>();
        try {
            List<Callable<MvcResult>> tasks = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                tasks.add(() -> send("race-1", body, signature, "ci.completed"));
            }
            for (Future<MvcResult> future : pool.invokeAll(tasks)) {
                MvcResult result = future.get();
                statuses.add(result.getResponse().getStatus());
                eventIds.add(eventIdOf(result.getResponse().getContentAsString()));
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(statuses).filteredOn(status -> status == 202).hasSize(1);
        assertThat(statuses).filteredOn(status -> status == 200).hasSize(3);
        // All four name the same event: the caller can deduplicate on the id it was given.
        assertThat(eventIds).doesNotContainNull().containsOnly(eventIds.get(0));
        assertThat(count("accepted_event")).isEqualTo(1);
        assertThat(count("outbox_record")).isEqualTo(1);
        assertThat(count("ingress_rejection")).isZero();
    }

    /** Pulls the id out of either response shape: {@code eventId} for 202, {@code duplicateOf} for 200. */
    private static String eventIdOf(String body) {
        java.util.regex.Matcher matcher =
                java.util.regex.Pattern.compile("\"(?:eventId|duplicateOf)\":\"([^\"]+)\"").matcher(body);
        return matcher.find() ? matcher.group(1) : null;
    }

    private UUID workspaceOf(String key) {
        return jdbc.queryForObject("select workspace_id from event_source where source_key = ?",
                UUID.class, key);
    }
}
