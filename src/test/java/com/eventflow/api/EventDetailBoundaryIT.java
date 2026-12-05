package com.eventflow.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.eventflow.security.JwtService;
import com.eventflow.source.EventSource;
import com.eventflow.source.EventSourceRepository;
import com.eventflow.source.SourceAdapter;
import com.eventflow.support.IntegrationSupport;
import com.jayway.jsonpath.JsonPath;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

/**
 * What one event's detail call is allowed to contain.
 *
 * <p>The body of a webhook is the sender's data, and it used to travel to the browser in two
 * places: a {@code payload} field the page unfolded, and a {@code rawPayload} field the page did
 * not even show. Folding is a display choice; the boundary is what leaves the server. So the
 * assertions here are on the response body, not on the rendered page, and they use values that
 * would be unmistakable in a leak.</p>
 *
 * <p>Both roles are checked because the finding was not about who may read an event - an operator
 * of the workspace may - but about what "read" returns. A viewer's page would have shown the same
 * body.</p>
 */
@SpringBootTest
@AutoConfigureMockMvc
class EventDetailBoundaryIT extends IntegrationSupport {

    /** Values nobody could confuse with a field name, so a leak cannot hide in a substring. */
    private static final String BODY = """
            {"environment":"prod-secret-marker","password":"hunter2-marker",
             "nested":{"token":"tok_live_9c1f-marker"},"attempt":3,"dry":false,"tags":["a","b"]}
            """;

    @Autowired
    private MockMvc mvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private JwtService jwt;
    @Autowired
    private EventSourceRepository sources;

    private UUID workspaceId;
    private UUID eventId;
    private String adminToken;
    private String viewerToken;

    @BeforeEach
    void setUp() {
        truncate(jdbc);
        workspaceId = UUID.randomUUID();
        jdbc.update("insert into workspace (id, slug, name) values (?, 'demo', 'Demo')", workspaceId);
        sources.insert(new EventSource(UUID.randomUUID(), workspaceId, "detail-source", "Detail source",
                SourceAdapter.GENERIC, "detail-secret", 300, 168, 1_048_576, true));
        UUID sourceId = sources.findByKey("detail-source").orElseThrow().id();

        eventId = UUID.randomUUID();
        jdbc.update("""
                insert into accepted_event (id, workspace_id, source_id, external_idempotency_key,
                                            payload_digest, event_type, received_at, raw_payload,
                                            payload_bytes)
                values (?, ?, ?, 'key-1', 'digest-1', 'ci.failed', now(), cast(? as jsonb), ?)
                """, eventId, workspaceId, sourceId, BODY, BODY.getBytes().length);

        adminToken = jwt.issue("admin", workspaceId, "ADMIN");
        viewerToken = jwt.issue("viewer", workspaceId, "VIEWER");
    }

    @Test
    @DisplayName("the detail response carries the shape of the body and none of its values")
    void detailIsShapeOnly() throws Exception {
        String body = mvc.perform(get("/api/events/" + eventId)
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        // Every marker in the fixture, plus the two names the old response used for the body.
        assertThat(body)
                .doesNotContain("prod-secret-marker")
                .doesNotContain("hunter2-marker")
                .doesNotContain("tok_live_9c1f-marker")
                .doesNotContain("\"rawPayload\"")
                .doesNotContain("\"payload\"");

        assertThat((Boolean) JsonPath.read(body, "$.payloadSummary.redacted")).isTrue();
        assertThat((Integer) JsonPath.read(body, "$.payloadSummary.bytes")).isEqualTo(BODY.getBytes().length);
        List<String> paths = JsonPath.read(body, "$.payloadSummary.fields[*].path");
        // The shape still answers what an operator asks first: are these the fields I expect?
        assertThat(paths).contains("environment", "password", "nested.token", "attempt", "dry", "tags[0]");
        List<String> types = JsonPath.read(body, "$.payloadSummary.fields[*].type");
        assertThat(types).anyMatch(type -> type.startsWith("string(")).contains("number", "boolean");

        // The rest of the story is untouched: the page is still usable.
        assertThat((String) JsonPath.read(body, "$.event.id")).isEqualTo(eventId.toString());
        assertThat(body).contains("payloadDigest");
    }

    @Test
    @DisplayName("a viewer sees the same response, because the boundary is not about the role")
    void viewerSeesTheSameBoundary() throws Exception {
        String body = mvc.perform(get("/api/events/" + eventId)
                        .header("Authorization", "Bearer " + viewerToken))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(body)
                .doesNotContain("prod-secret-marker")
                .doesNotContain("hunter2-marker")
                .doesNotContain("tok_live_9c1f-marker");
        assertThat((Boolean) JsonPath.read(body, "$.payloadSummary.redacted")).isTrue();
    }

    @Test
    @DisplayName("the MCP tool reads the same boundary, so there is one answer and not two")
    void mcpToolReadsTheSameBoundary() throws Exception {
        // Through the HTTP endpoint the agent actually uses, not the Java method: the tool surface is
        // a read interface like any other, and this is where it would drift.
        String call = """
                {"jsonrpc":"2.0","id":1,"method":"tools/call",
                 "params":{"name":"get_event","arguments":{"eventId":"%s"}}}
                """.formatted(eventId);

        String body = mvc.perform(post("/mcp")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(call))
                .andReturn().getResponse().getContentAsString();

        // MCP may be disabled on an instance; then there is nothing to leak through it and nothing
        // to assert. The suite runs with it enabled (see the mcp tests), so this is a guard, not an
        // escape hatch.
        if (body.contains("disabled")) {
            return;
        }
        assertThat(body)
                .doesNotContain("prod-secret-marker")
                .doesNotContain("hunter2-marker")
                .doesNotContain("tok_live_9c1f-marker")
                .contains("payloadSummary");
    }
}
