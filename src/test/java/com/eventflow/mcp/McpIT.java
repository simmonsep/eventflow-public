package com.eventflow.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.eventflow.security.JwtService;
import com.eventflow.source.EventSource;
import com.eventflow.source.EventSourceRepository;
import com.eventflow.source.SourceAdapter;
import com.eventflow.support.DiagnosisFixtures;
import com.eventflow.support.IntegrationSupport;
import com.jayway.jsonpath.JsonPath;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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
 * The MCP surface, called the way a client calls it: JSON-RPC over HTTP with a bearer token.
 *
 * <p>The point of these tests is that an agent is a caller like any other. It gets one workspace,
 * read-only tools, and the same 404 that a person would get for a resource in another workspace — not
 * because the tool checks, but because the tool resolves the workspace from the same verified token
 * the REST API uses.</p>
 */
@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class McpIT extends IntegrationSupport {

    private static final String SECRET = "mcp-source-secret";
    private static final String SOURCE_KEY = "mcp-source";

    /** A generous per-minute ceiling: the rate limit has its own test, with its own small numbers. */
    @DynamicPropertySource
    static void mcpConfig(DynamicPropertyRegistry registry) {
        registry.add("eventflow.mcp.max-calls-per-minute", () -> "500");
        registry.add("eventflow.mcp.max-window-hours", () -> "168");
        registry.add("eventflow.mcp.max-payload-chars", () -> "64");
    }

    @Autowired
    private MockMvc mvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private EventSourceRepository sources;
    @Autowired
    private JwtService jwt;

    private UUID workspaceId;
    private UUID eventId;
    private String admin;

    @BeforeEach
    void setUp() throws Exception {
        truncate(jdbc);
        workspaceId = UUID.randomUUID();
        sources.insertWorkspace(workspaceId, "demo", "EventFlow demo workspace");
        sources.insert(new EventSource(UUID.randomUUID(), workspaceId, SOURCE_KEY, "MCP source",
                SourceAdapter.GENERIC, SECRET, 300, 168, 1_048_576, true));
        eventId = DiagnosisFixtures.event(jdbc, sources, workspaceId, SOURCE_KEY, "ci.failed",
                "{\"note\":\"" + "x".repeat(200) + "\"}");
        UUID target = DiagnosisFixtures.target(jdbc, workspaceId, "mcp-target");
        UUID rule = DiagnosisFixtures.rule(jdbc, workspaceId, target, "ci.failed");
        DiagnosisFixtures.routingRun(jdbc, eventId, 1, 1);
        UUID decision = DiagnosisFixtures.decision(jdbc, workspaceId, eventId, rule, target,
                "http://127.0.0.1:1/mcp-target");
        UUID delivery = DiagnosisFixtures.delivery(jdbc, workspaceId, eventId, target, decision,
                "FAILED", 2, 500, "HTTP_5XX", 0);
        DiagnosisFixtures.attempt(jdbc, delivery, 0, 1, "RETRYABLE", 500, "HTTP_5XX", 90);
        DiagnosisFixtures.attempt(jdbc, delivery, 0, 2, "RETRYABLE", 500, "HTTP_5XX", 95);
        admin = login("admin", "test-admin");
    }

    @Test
    @DisplayName("initialize and tools/list describe a read-only server")
    void handshake() throws Exception {
        String init = rpc("""
                {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18"}}
                """);
        assertThat(JsonPath.<String>read(init, "$.result.protocolVersion")).isEqualTo("2025-06-18");
        assertThat(JsonPath.<String>read(init, "$.result.serverInfo.name")).isEqualTo("eventflow");
        assertThat(JsonPath.<Object>read(init, "$.result.capabilities.tools")).isNotNull();

        String list = rpc("""
                {"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}
                """);
        List<Map<String, Object>> tools = JsonPath.read(list, "$.result.tools");
        assertThat(tools).extracting(t -> t.get("name"))
                .containsExactlyInAnyOrder("get_event", "list_delivery_attempts",
                        "aggregate_failures", "get_metrics", "get_diagnosis");
        // Every tool advertises itself as read-only, and none of the names suggests otherwise.
        assertThat(tools).allSatisfy(tool -> {
            assertThat((Map<String, Object>) tool.get("annotations")).containsEntry("readOnlyHint", true);
            assertThat(tool.get("inputSchema")).isNotNull();
        });
        assertThat(tools).extracting(t -> (String) t.get("name"))
                .noneMatch(name -> name.matches(".*(retry|replay|delete|create|update|disable).*"));
    }

    @Test
    @DisplayName("a tool call returns the caller's own data and the shape of the body, not the body")
    void getEvent() throws Exception {
        String body = callTool("get_event", "{\"eventId\":\"" + eventId + "\"}");
        assertThat(JsonPath.<Boolean>read(body, "$.result.isError")).isFalse();
        String payload = JsonPath.read(body, "$.result.content[0].text");
        assertThat(JsonPath.<String>read(payload, "$.event.id")).isEqualTo(eventId.toString());
        assertThat(JsonPath.<Integer>read(payload, "$.event.payloadBytes")).isPositive();
        // The fixture body is one 200-character note. A tool used to hand back 64 characters of it;
        // now it hands back the path and the length, and 200 x's appear nowhere in the response.
        assertThat(JsonPath.<Boolean>read(payload, "$.payloadSummary.redacted")).isTrue();
        assertThat(JsonPath.<List<String>>read(payload, "$.payloadSummary.fields[*].path"))
                .containsExactly("note");
        assertThat(JsonPath.<List<String>>read(payload, "$.payloadSummary.fields[*].type"))
                .containsExactly("string(200)");
        // The summary has a `note` key of its own, so "no note key anywhere" would be the wrong
        // question. The value is 200 x's: any excerpt of it shows a run of them, and none may appear.
        assertThat(payload).doesNotContain("x".repeat(20));
        assertThat(JsonPath.<Boolean>read(payload, "$.untrusted")).isTrue();
    }

    @Test
    @DisplayName("another workspace's event is indistinguishable from one that does not exist")
    void foreignEventIsNotFound() throws Exception {
        UUID other = UUID.randomUUID();
        String slug = "other-" + other.toString().substring(0, 8);
        sources.insertWorkspace(other, slug, "Other");
        sources.insert(new EventSource(UUID.randomUUID(), other, slug, "Other", SourceAdapter.GENERIC,
                "other-secret", 300, 168, 1_048_576, true));
        UUID foreignEvent = DiagnosisFixtures.event(jdbc, sources, other, slug, "ci.failed", "{}");

        String body = callTool("get_event", "{\"eventId\":\"" + foreignEvent + "\"}");
        assertThat(JsonPath.<Boolean>read(body, "$.result.isError")).isTrue();
        assertThat(JsonPath.<String>read(body, "$.result.content[0].text")).contains("not found");
        // Nothing about the event leaks through the error.
        assertThat(body).doesNotContain("ci.failed");
        // The same answer, in the same shape, for an id that exists nowhere at all.
        String missing = callTool("get_event", "{\"eventId\":\"" + UUID.randomUUID() + "\"}");
        assertThat(JsonPath.<String>read(missing, "$.result.content[0].text"))
                .matches("event [0-9a-f-]{36} not found");
        assertThat(JsonPath.<String>read(body, "$.result.content[0].text"))
                .matches("event [0-9a-f-]{36} not found");
    }

    @Test
    @DisplayName("delivery attempts and the failure aggregate are readable")
    void attemptsAndAggregate() throws Exception {
        String attempts = callTool("list_delivery_attempts", "{\"eventId\":\"" + eventId + "\"}");
        String text = JsonPath.read(attempts, "$.result.content[0].text");
        List<Map<String, Object>> deliveries = JsonPath.read(text, "$.deliveries");
        assertThat(deliveries).hasSize(1);
        assertThat((List<?>) deliveries.get(0).get("attemptLog")).hasSize(2);

        String aggregate = callTool("aggregate_failures", "{\"windowHours\":999999}");
        String aggregateText = JsonPath.read(aggregate, "$.result.content[0].text");
        assertThat(JsonPath.<Integer>read(aggregateText, "$.effectiveWindowHours")).isEqualTo(168);
        assertThat(JsonPath.<Boolean>read(aggregateText, "$.clamped")).isTrue();
        assertThat(JsonPath.<Integer>read(aggregateText, "$.failedDeliveries")).isEqualTo(1);
        assertThat(JsonPath.<List<Map<String, Object>>>read(aggregateText, "$.byErrorClass"))
                .anySatisfy(row -> assertThat(row.get("errorClass")).isEqualTo("HTTP_5XX"));
    }

    @Test
    @DisplayName("the dashboard metrics are reachable over MCP")
    void metrics() throws Exception {
        String body = callTool("get_metrics", "{}");
        String text = JsonPath.read(body, "$.result.content[0].text");
        assertThat(JsonPath.<Integer>read(text, "$.accepted24h")).isEqualTo(1);
        assertThat(JsonPath.<Integer>read(text, "$.failedDeliveries")).isEqualTo(1);
    }

    @Test
    @DisplayName("an unregistered tool is a protocol error, not a tool result")
    void unknownTool() throws Exception {
        String body = rpc("""
                {"jsonrpc":"2.0","id":9,"method":"tools/call",
                 "params":{"name":"delete_all_events","arguments":{}}}
                """);
        assertThat(JsonPath.<Integer>read(body, "$.error.code")).isEqualTo(-32602);
        assertThat(JsonPath.<String>read(body, "$.error.message")).contains("unknown tool");
        assertThat(jdbc.queryForObject("select count(*) from accepted_event", Integer.class)).isEqualTo(1);
    }

    @Test
    @DisplayName("no token, no MCP: the endpoint is behind the same filter as the REST API")
    void unauthenticated() throws Exception {
        mvc.perform(post("/mcp").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("a stateless server answers GET with 405, as the specification allows")
    void noEventStream() throws Exception {
        mvc.perform(get("/mcp").header("Authorization", "Bearer " + admin))
                .andExpect(status().isMethodNotAllowed());
    }

    @Test
    @DisplayName("a notification gets no body")
    void notificationHasNoResponse() throws Exception {
        mvc.perform(post("/mcp").header("Authorization", "Bearer " + admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}"))
                .andExpect(status().isAccepted());
    }

    // --- helpers ---------------------------------------------------------------------------

    private String callTool(String name, String args) throws Exception {
        return rpc("""
                {"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"%s","arguments":%s}}
                """.formatted(name, args));
    }

    private String rpc(String body) throws Exception {
        return mvc.perform(post("/mcp").header("Authorization", "Bearer " + admin)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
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
}
