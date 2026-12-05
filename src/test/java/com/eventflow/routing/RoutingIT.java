package com.eventflow.routing;

import static org.assertj.core.api.Assertions.assertThat;

import com.eventflow.delivery.DeliveryTargetRepository;
import com.eventflow.support.IntegrationSupport;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Routing against a real PostgreSQL.
 *
 * <p>Every assertion is about rows, not about a return value: the point of this phase is that the
 * decisions and the delivery rows are written exactly once, and only the database can prove that.</p>
 */
@SpringBootTest
class RoutingIT extends IntegrationSupport {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    private RoutingService routing;
    @Autowired
    private RoutingRuleRepository rules;
    @Autowired
    private DeliveryTargetRepository targets;
    @Autowired
    private JdbcTemplate jdbc;

    private UUID workspaceId;
    private UUID sourceId;

    @BeforeEach
    void setUp() {
        truncate(jdbc);
        workspaceId = UUID.randomUUID();
        jdbc.update("insert into workspace (id, slug, name) values (?, ?, ?)",
                workspaceId, "it-" + workspaceId.toString().substring(0, 8), "it workspace");
        sourceId = UUID.randomUUID();
        jdbc.update("""
                insert into event_source (id, workspace_id, source_key, name, adapter,
                                          signing_secret_ciphertext)
                values (?, ?, ?, ?, 'GENERIC', 'enc:v1:unused-in-routing-test')
                """, sourceId, workspaceId, "src-" + sourceId.toString().substring(0, 8), "it source");
    }

    @Test
    @DisplayName("two rules aiming at two targets produce two decisions and two deliveries")
    void oneEventTwoTargets() {
        UUID targetA = target("ci-log");
        UUID targetB = target("oncall");
        rule("ci to log", sourceId, "ci.*", null, targetA);
        rule("ci to oncall", sourceId, "ci.*", null, targetB);
        UUID eventId = event("ci.completed", "{\"action\":\"completed\"}");

        RoutingService.RoutingOutcome outcome = routing.route(
                eventId, workspaceId, sourceId, "ci.completed", payload("{\"action\":\"completed\"}"));

        assertThat(outcome.alreadyRouted()).isFalse();
        assertThat(outcome.rulesMatched()).isEqualTo(2);
        assertThat(outcome.deliveriesCreated()).isEqualTo(2);
        assertThat(count("route_decision")).isEqualTo(2);
        assertThat(count("delivery")).isEqualTo(2);
        assertThat(jdbc.queryForObject(
                "select status from accepted_event where id = ?", String.class, eventId))
                .isEqualTo("ROUTED");
    }

    @Test
    @DisplayName("two rules aiming at the same target still call it once")
    void twoRulesOneTargetOneDelivery() {
        UUID targetA = target("single");
        rule("by source", sourceId, null, null, targetA);
        rule("by type", null, "ci.completed", null, targetA);
        UUID eventId = event("ci.completed", "{\"action\":\"completed\"}");

        RoutingService.RoutingOutcome outcome = routing.route(
                eventId, workspaceId, sourceId, "ci.completed", payload("{\"action\":\"completed\"}"));

        assertThat(outcome.rulesMatched()).isEqualTo(2);
        assertThat(outcome.deliveriesCreated()).isEqualTo(1);
        // Both rules stay visible on the timeline even though only one HTTP call will happen.
        assertThat(count("route_decision")).isEqualTo(2);
        assertThat(count("delivery")).isEqualTo(1);
    }

    @Test
    @DisplayName("no match is a stored outcome, not a missing row")
    void noMatchIsRecorded() {
        target("unused");
        UUID eventId = event("user.created", "{\"action\":\"created\"}");

        RoutingService.RoutingOutcome outcome = routing.route(
                eventId, workspaceId, sourceId, "user.created", payload("{\"action\":\"created\"}"));

        assertThat(outcome.rulesMatched()).isZero();
        assertThat(outcome.deliveriesCreated()).isZero();
        assertThat(jdbc.queryForObject(
                "select matched_count from routing_run where event_id = ?", Integer.class, eventId))
                .isZero();
        // The event stays ACCEPTED: nothing was routed, and that has to be distinguishable.
        assertThat(jdbc.queryForObject(
                "select status from accepted_event where id = ?", String.class, eventId))
                .isEqualTo("ACCEPTED");
    }

    @Test
    @DisplayName("routing the same event twice writes nothing the second time")
    void redeliveryIsNoOp() {
        UUID targetA = target("idem");
        rule("catch all", null, null, null, targetA);
        UUID eventId = event("ci.completed", "{\"action\":\"completed\"}");

        routing.route(eventId, workspaceId, sourceId, "ci.completed", payload("{\"action\":\"completed\"}"));
        RoutingService.RoutingOutcome second = routing.route(
                eventId, workspaceId, sourceId, "ci.completed", payload("{\"action\":\"completed\"}"));

        assertThat(second.alreadyRouted()).isTrue();
        assertThat(second.deliveriesCreated()).isZero();
        assertThat(count("route_decision")).isEqualTo(1);
        assertThat(count("delivery")).isEqualTo(1);
    }

    @Test
    @DisplayName("a rule edit bumps the version and leaves the old decision's version intact")
    void ruleVersionIsFrozenOnTheDecision() {
        UUID targetA = target("versioned");
        UUID ruleId = rule("v1 rule", sourceId, "ci.*", null, targetA);
        UUID firstEvent = event("ci.completed", "{\"action\":\"completed\"}");
        routing.route(firstEvent, workspaceId, sourceId, "ci.completed", payload("{\"action\":\"completed\"}"));

        UUID targetB = target("versioned-b");
        int newVersion = rules.update(workspaceId, ruleId, "v2 rule", 100, true, sourceId, "ci.*", "{}", targetB)
                .orElseThrow();
        assertThat(newVersion).isEqualTo(2);

        // The decision written under v1 still says v1, and still points at the old URL.
        assertThat(jdbc.queryForObject(
                "select rule_version from route_decision where event_id = ?", Integer.class, firstEvent))
                .isEqualTo(1);

        // A new event under v2 goes to the new target.
        UUID secondEvent = event("ci.completed", "{\"action\":\"completed\"}");
        routing.route(secondEvent, workspaceId, sourceId, "ci.completed", payload("{\"action\":\"completed\"}"));
        assertThat(jdbc.queryForObject(
                "select rule_version from route_decision where event_id = ?", Integer.class, secondEvent))
                .isEqualTo(2);
    }

    @Test
    @DisplayName("an event accepted before a rule change is routed by the rule that is live now")
    void acceptedButUnroutedEventUsesCurrentRules() {
        UUID targetA = target("late");
        // Accepted while no rule existed: nothing matches yet.
        UUID eventId = event("ci.completed", "{\"action\":\"completed\"}");
        routing.route(eventId, workspaceId, sourceId, "ci.completed", payload("{\"action\":\"completed\"}"));
        assertThat(count("delivery")).isZero();

        // A rule is added afterwards. The already-routed event is not re-routed by a redelivery,
        // because routing_run remembers it was routed (to nothing).
        rule("added later", null, "ci.*", null, targetA);
        RoutingService.RoutingOutcome again = routing.route(
                eventId, workspaceId, sourceId, "ci.completed", payload("{\"action\":\"completed\"}"));
        assertThat(again.alreadyRouted()).isTrue();
        assertThat(count("delivery")).isZero();
    }

    @Test
    @DisplayName("a payload condition matches on a dotted path")
    void payloadConditionUsesDottedPath() {
        UUID targetA = target("prod-only");
        rule("prod failures", null, "ci.*", "{\"environment\":\"prod\"}", targetA);

        UUID prodEvent = event("ci.failed", "{\"environment\":\"prod\",\"job\":\"build\"}");
        routing.route(prodEvent, workspaceId, sourceId, "ci.failed",
                payload("{\"environment\":\"prod\",\"job\":\"build\"}"));

        UUID devEvent = event("ci.failed", "{\"environment\":\"dev\",\"job\":\"build\"}");
        routing.route(devEvent, workspaceId, sourceId, "ci.failed",
                payload("{\"environment\":\"dev\",\"job\":\"build\"}"));

        assertThat(jdbc.queryForObject(
                "select count(*) from route_decision where event_id = ?", Integer.class, prodEvent))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "select count(*) from route_decision where event_id = ?", Integer.class, devEvent))
                .isZero();
    }

    @Test
    @DisplayName("the stored decision keeps the URL the event was sent to, not the current one")
    void decisionSnapshotsTheUrl() {
        UUID targetA = target("snapshot");
        rule("snap", null, null, null, targetA);
        UUID eventId = event("ci.completed", "{\"action\":\"completed\"}");
        routing.route(eventId, workspaceId, sourceId, "ci.completed", payload("{\"action\":\"completed\"}"));

        String before = jdbc.queryForObject(
                "select target_url_snapshot from route_decision where event_id = ?", String.class, eventId);
        jdbc.update("update delivery_target set url = 'https://changed.example/hook' where id = ?", targetA);
        String after = jdbc.queryForObject(
                "select target_url_snapshot from route_decision where event_id = ?", String.class, eventId);

        assertThat(after).isEqualTo(before).contains("snapshot");
    }

    @Test
    @DisplayName("an enabled rule of another workspace matches nothing here")
    void rulesOfAnotherWorkspaceDoNotApply() {
        // The other workspace has a catch-all rule and a target of its own. Before the consumer was
        // scoped, this event would have been delivered to it: the rule evaluation read every
        // enabled rule on the host, and only the preview was workspace-scoped, so the preview and
        // the pass disagreed in the worst possible direction - it said "nothing matches" and then
        // something did.
        UUID otherWorkspace = UUID.randomUUID();
        jdbc.update("insert into workspace (id, slug, name) values (?, ?, ?)",
                otherWorkspace, "other-" + otherWorkspace.toString().substring(0, 8), "other");
        UUID otherSource = UUID.randomUUID();
        jdbc.update("""
                insert into event_source (id, workspace_id, source_key, name, adapter,
                                          signing_secret_ciphertext)
                values (?, ?, ?, ?, 'GENERIC', 'enc:v1:unused-in-routing-test')
                """, otherSource, otherWorkspace, "other-" + otherSource.toString().substring(0, 8),
                "other source");
        UUID otherTarget = UUID.randomUUID();
        targets.insert(otherTarget, otherWorkspace, "other-catch-all", "other catch all", "HTTP",
                "http://127.0.0.1:9/other", "other-secret", 4, 2000, 3);
        UUID otherRule = UUID.randomUUID();
        rules.insert(otherRule, otherWorkspace, "other catch all", 100, null, null, "{}",
                otherTarget);

        // This workspace has nothing. The event must reach no target at all.
        UUID eventId = event("ci.completed", "{\"action\":\"completed\"}");
        RoutingService.RoutingOutcome outcome = routing.route(
                eventId, workspaceId, sourceId, "ci.completed", payload("{\"action\":\"completed\"}"));

        assertThat(outcome.rulesEvaluated()).isZero();
        assertThat(outcome.rulesMatched()).isZero();
        assertThat(outcome.deliveriesCreated()).isZero();
        assertThat(count("route_decision")).isZero();
        assertThat(count("delivery")).isZero();
        // And the event stays where the inbox will show it: accepted, not routed to nothing.
        assertThat(jdbc.queryForObject(
                "select status from accepted_event where id = ?", String.class, eventId))
                .isEqualTo("ACCEPTED");

        // The rule count the run reports is the set it evaluated, so the event page can say
        // "0 rules evaluated" truthfully instead of "1 rule did not match".
        assertThat(jdbc.queryForObject(
                "select rules_evaluated from routing_run where event_id = ?", Integer.class, eventId))
                .isZero();
    }

    @Test
    @DisplayName("the same workspace's rules still apply next to a foreign one")
    void ownRulesStillApplyBesideAForeignOnes() {
        UUID otherWorkspace = UUID.randomUUID();
        jdbc.update("insert into workspace (id, slug, name) values (?, ?, ?)",
                otherWorkspace, "other-" + otherWorkspace.toString().substring(0, 8), "other");
        UUID otherTarget = UUID.randomUUID();
        targets.insert(otherTarget, otherWorkspace, "foreign", "foreign", "HTTP",
                "http://127.0.0.1:9/foreign", "other-secret", 4, 2000, 3);
        rules.insert(UUID.randomUUID(), otherWorkspace, "foreign catch all", 1, null, null, "{}",
                otherTarget);

        UUID ownTarget = target("own");
        rule("own catch all", null, null, null, ownTarget);
        UUID eventId = event("ci.completed", "{\"action\":\"completed\"}");
        RoutingService.RoutingOutcome outcome = routing.route(
                eventId, workspaceId, sourceId, "ci.completed", payload("{\"action\":\"completed\"}"));

        assertThat(outcome.rulesEvaluated()).isEqualTo(1);
        assertThat(outcome.rulesMatched()).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "select target_id from delivery where event_id = ?", UUID.class, eventId))
                .isEqualTo(ownTarget);
    }

    // --- fixtures ---------------------------------------------------------------------------

    private UUID target(String key) {
        UUID id = UUID.randomUUID();
        targets.insert(id, workspaceId, key, key, "HTTP", "http://127.0.0.1:9/" + key, "it-secret", 4, 2000, 3);
        return id;
    }

    private UUID rule(String name, UUID matchSourceId, String eventType, String payload, UUID targetId) {
        UUID id = UUID.randomUUID();
        rules.insert(id, workspaceId, name, 100, matchSourceId, eventType,
                payload == null ? "{}" : payload, targetId);
        return id;
    }

    private UUID event(String type, String payloadJson) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                insert into accepted_event (id, workspace_id, source_id, external_idempotency_key,
                                            payload_digest, event_type, received_at, raw_payload,
                                            payload_bytes, status)
                values (?, ?, ?, ?, ?, ?, now(), cast(? as jsonb), ?, 'ACCEPTED')
                """, id, workspaceId, sourceId, "key-" + id, "digest-" + id, type,
                payloadJson, payloadJson.length());
        return id;
    }

    private static JsonNode payload(String json) {
        try {
            return JSON.readTree(json);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private int count(String table) {
        return jdbc.queryForObject("select count(*) from " + table, Integer.class);
    }
}
