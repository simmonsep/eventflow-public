package com.eventflow.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.eventflow.delivery.DeliveryTargetRepository;
import com.eventflow.security.JwtService;
import com.eventflow.source.EventSource;
import com.eventflow.source.EventSourceRepository;
import com.eventflow.source.SourceAdapter;
import com.eventflow.support.IntegrationSupport;
import com.jayway.jsonpath.JsonPath;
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
 * The rule boundary at the API level: what an admin of one workspace can see, preview, create and
 * edit.
 *
 * <p>The service-level test in {@link RoutingIT} proves the consumer is scoped. This one proves the
 * three other doors into the same table are scoped the same way — the list, the preview that the
 * editor trusts, and the write. A rule editor is a preview plus a save; if either half reads a wider
 * set than the consumer, the editor is lying to the person using it.</p>
 */
@SpringBootTest
@AutoConfigureMockMvc
class RuleScopeIT extends IntegrationSupport {

    @Autowired
    private MockMvc mvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private JwtService jwt;
    @Autowired
    private EventSourceRepository sources;
    @Autowired
    private DeliveryTargetRepository targets;

    private UUID mine;
    private UUID theirs;
    private UUID mySourceId;
    private UUID myTargetId;
    private UUID theirSourceId;
    private UUID theirTargetId;
    private UUID theirRuleId;
    private String myToken;

    @BeforeEach
    void setUp() {
        truncate(jdbc);
        mine = UUID.randomUUID();
        theirs = UUID.randomUUID();
        jdbc.update("insert into workspace (id, slug, name) values (?, 'mine', 'Mine')", mine);
        jdbc.update("insert into workspace (id, slug, name) values (?, 'theirs', 'Theirs')", theirs);

        // Through the repository so the stored secrets are encrypted like every real row.
        sources.insert(new EventSource(UUID.randomUUID(), mine, "mine-source", "Mine source",
                SourceAdapter.GENERIC, "mine-secret", 300, 168, 1_048_576, true));
        sources.insert(new EventSource(UUID.randomUUID(), theirs, "their-source", "Their source",
                SourceAdapter.GENERIC, "their-secret", 300, 168, 1_048_576, true));
        mySourceId = sources.findByKey("mine-source").orElseThrow().id();
        theirSourceId = sources.findByKey("their-source").orElseThrow().id();

        myTargetId = UUID.randomUUID();
        targets.insert(myTargetId, mine, "mine-target", "Mine target", "HTTP",
                "https://example.test/mine", "mine-target-secret", 4, 5000, 5);
        theirTargetId = UUID.randomUUID();
        targets.insert(theirTargetId, theirs, "their-target", "Their target", "HTTP",
                "https://example.test/theirs", "their-target-secret", 4, 5000, 5);
        theirRuleId = UUID.randomUUID();
        jdbc.update("""
                insert into routing_rule (id, workspace_id, name, priority, match_source_id,
                                          match_event_type, match_payload, target_id)
                values (?, ?, 'their catch all', 1, null, null, '{}'::jsonb, ?)
                """, theirRuleId, theirs, theirTargetId);

        myToken = jwt.issue("me", mine, "ADMIN");
    }

    @Test
    @DisplayName("the rule list shows this workspace's rules and only those")
    void listIsScoped() throws Exception {
        String body = mvc.perform(get("/api/rules").header("Authorization", "Bearer " + myToken))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(body).doesNotContain("their catch all");
        assertThat((java.util.List<?>) JsonPath.read(body, "$")).isEmpty();
    }

    @Test
    @DisplayName("the preview evaluates this workspace's enabled rules, so it agrees with the consumer")
    void previewIsScoped() throws Exception {
        String body = mvc.perform(post("/api/rules/preview")
                        .header("Authorization", "Bearer " + myToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"eventType\":\"ci.failed\",\"payload\":{\"environment\":\"prod\"}}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat((Integer) JsonPath.read(body, "$.rulesEvaluated")).isZero();
        assertThat((java.util.List<?>) JsonPath.read(body, "$.rows")).isEmpty();
        // The same empty answer the consumer gives: this is the contract the editor displays.
        assertThat((Integer) JsonPath.read(body, "$.rulesMatched")).isZero();
    }

    @Test
    @DisplayName("a preview with a sample payload answers with a match, not an error")
    void previewMatchesASamplePayload() throws Exception {
        // The preview used to bind its sample event straight into the Jackson 2 document model,
        // which the Jackson 3 web converter cannot construct: every preview that carried a payload
        // came back 500 before the method ran, and the editor showed "the server failed" for a
        // request that never reached the matcher.
        jdbc.update("""
                insert into routing_rule (id, workspace_id, name, priority, match_source_id,
                                          match_event_type, match_payload, target_id)
                values (?, ?, 'prod failures', 10, null, 'ci.*',
                        '{"environment":"prod"}'::jsonb, ?)
                """, UUID.randomUUID(), mine, myTargetId);

        String hit = mvc.perform(post("/api/rules/preview")
                        .header("Authorization", "Bearer " + myToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"eventType":"ci.failed",
                                 "payload":{"environment":"prod","job":"build-7"}}
                                """))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat((Integer) JsonPath.read(hit, "$.rulesMatched")).isEqualTo(1);
        assertThat((String) JsonPath.read(hit, "$.rows[0].reason")).contains("environment=prod");
        @SuppressWarnings("unchecked")
        java.util.List<String> destinations = (java.util.List<String>) JsonPath.read(hit, "$.targets");
        assertThat(destinations).containsExactly("mine-target");

        // And the same rule says no to a sample that does not carry the condition.
        String miss = mvc.perform(post("/api/rules/preview")
                        .header("Authorization", "Bearer " + myToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"eventType":"ci.failed","payload":{"environment":"staging"}}
                                """))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat((Integer) JsonPath.read(miss, "$.rulesMatched")).isZero();
        assertThat((String) JsonPath.read(miss, "$.rows[0].reason")).contains("staging");
    }

    @Test
    @DisplayName("a rule cannot name a source from another workspace")
    void createRefusesAForeignSource() throws Exception {
        mvc.perform(post("/api/rules")
                        .header("Authorization", "Bearer " + myToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"nope","priority":10,"matchSourceId":"%s",
                                 "matchEventType":"ci.*","targetKey":"mine-target"}
                                """.formatted(theirSourceId)))
                .andExpect(status().isBadRequest());

        assertThat(jdbc.queryForObject("select count(*) from routing_rule where workspace_id = ?",
                Integer.class, mine)).isZero();
    }

    @Test
    @DisplayName("a rule can name a source it owns")
    void createAcceptsAnOwnSource() throws Exception {
        mvc.perform(post("/api/rules")
                        .header("Authorization", "Bearer " + myToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"by source","priority":10,"matchSourceId":"%s",
                                 "matchEventType":"ci.*","targetKey":"mine-target"}
                                """.formatted(mySourceId)))
                .andExpect(status().isOk());

        assertThat(jdbc.queryForObject("select count(*) from routing_rule where workspace_id = ?",
                Integer.class, mine)).isEqualTo(1);
    }

    @Test
    @DisplayName("a rule of another workspace cannot be edited by its id")
    void updateCannotReachAcross() throws Exception {
        mvc.perform(put("/api/rules/" + theirRuleId)
                        .header("Authorization", "Bearer " + myToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"hijacked","priority":1,"enabled":false,
                                 "targetKey":"mine-target"}
                                """))
                .andExpect(status().isNotFound());

        assertThat(jdbc.queryForObject("select name from routing_rule where id = ?", String.class,
                theirRuleId)).isEqualTo("their catch all");
        assertThat(jdbc.queryForObject("select enabled from routing_rule where id = ?",
                Boolean.class, theirRuleId)).isTrue();
    }
}
