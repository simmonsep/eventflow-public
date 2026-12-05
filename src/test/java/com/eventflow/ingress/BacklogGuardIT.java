package com.eventflow.ingress;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;

import com.eventflow.common.Hashes;
import com.eventflow.outbox.OutboxRepository;
import com.eventflow.source.EventSource;
import com.eventflow.source.EventSourceRepository;
import com.eventflow.source.SourceAdapter;
import com.eventflow.support.IntegrationSupport;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;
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
 * The backlog guard, tested with the limit set to one record so the boundary is reachable.
 *
 * <p>The point is the ordering: the refusal must happen before anything is written, and it must not
 * touch the events that were already accepted.</p>
 */
@SpringBootTest(properties = "eventflow.ingress.max-pending-outbox=1")
@AutoConfigureMockMvc
class BacklogGuardIT extends IntegrationSupport {

    private static final String SECRET = "it-secret";
    private static final String SOURCE_KEY = "it-generic";
    private static final byte[] BODY = "{\"action\":\"completed\"}".getBytes(StandardCharsets.UTF_8);

    @Autowired
    private MockMvc mvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private EventSourceRepository sources;
    @Autowired
    private OutboxRepository outbox;
    @Autowired
    private MeterRegistry meters;

    /** The counter is absent until something is refused, so an absent meter counts as zero. */
    private double refusals(String code) {
        var counter = meters.find("eventflow.ingress.rejected").tag("code", code).counter();
        return counter == null ? 0 : counter.count();
    }

    @BeforeEach
    void reset() {
        truncate(jdbc);
        UUID workspaceId = UUID.randomUUID();
        sources.insertWorkspace(workspaceId, "it", "Integration test workspace");
        sources.insert(new EventSource(UUID.randomUUID(), workspaceId, SOURCE_KEY, "IT source",
                SourceAdapter.GENERIC, SECRET, 300, 168, 1048576, true));
    }

    private static String signature(byte[] body) {
        String timestamp = String.valueOf(Instant.now().getEpochSecond());
        byte[] head = (timestamp + ".").getBytes(StandardCharsets.UTF_8);
        byte[] joined = new byte[head.length + body.length];
        System.arraycopy(head, 0, joined, 0, head.length);
        System.arraycopy(body, 0, joined, head.length, body.length);
        return "t=" + timestamp + ",v1=" + Hashes.hmacSha256Hex(Hashes.utf8(SECRET), joined);
    }

    @Test
    @DisplayName("a full outbox refuses new work with 503 and keeps the accepted events")
    void refusesWhenOutboxIsFull() throws Exception {
        // One pending record is already the whole budget.
        outbox.insert(UUID.randomUUID(), UUID.randomUUID(), "eventflow.events.v1", "{\"probe\":true}");
        long acceptedBefore = jdbc.queryForObject("select count(*) from accepted_event", Long.class);
        double refusalsBefore = refusals("outbox_backlog");

        MvcResult refused = mvc.perform(post("/api/v1/ingest/" + SOURCE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(BODY)
                        .header(IngressHeaders.SIGNATURE, signature(BODY))
                        .header(IngressHeaders.IDEMPOTENCY_KEY, "backlog-1")
                        .header(IngressHeaders.EVENT_TYPE, "ci.completed"))
                .andExpect(header().string("Retry-After", "5"))
                .andReturn();

        assertThat(refused.getResponse().getStatus()).isEqualTo(503);
        assertThat(refused.getResponse().getContentAsString()).contains("outbox_backlog");
        assertThat(jdbc.queryForObject("select count(*) from accepted_event", Long.class)).isEqualTo(acceptedBefore);
        assertThat(jdbc.queryForObject("select count(*) from outbox_record", Long.class)).isEqualTo(1);
        // A refusal nobody can see on a dashboard is a refusal an operator learns about from the
        // sender. The other refusals are counted; this one was not, which is why the benchmark
        // found it rather than a reviewer.
        assertThat(refusals("outbox_backlog")).isEqualTo(refusalsBefore + 1);
    }
}
