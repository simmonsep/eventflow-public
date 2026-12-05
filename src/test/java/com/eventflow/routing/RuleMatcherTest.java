package com.eventflow.routing;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The matcher in isolation. Fast, so the edge cases of the condition language are cheap to pin
 * down; the integration test then proves the same code writes the right rows.
 */
class RuleMatcherTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final UUID SOURCE = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID OTHER_SOURCE = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final UUID TARGET = UUID.fromString("33333333-3333-3333-3333-333333333333");

    private final RuleMatcher matcher = new RuleMatcher();

    @Test
    @DisplayName("a null pattern matches every type, and so does *")
    void wildcardAll() {
        assertThat(RuleMatcher.typeMatches(null, "ci.completed")).isTrue();
        assertThat(RuleMatcher.typeMatches("  ", "ci.completed")).isTrue();
        assertThat(RuleMatcher.typeMatches("*", "anything.at.all")).isTrue();
    }

    @Test
    @DisplayName("a trailing wildcard matches the prefix, and only the prefix")
    void trailingWildcard() {
        assertThat(RuleMatcher.typeMatches("ci.*", "ci.completed")).isTrue();
        assertThat(RuleMatcher.typeMatches("ci.*", "ci.failed")).isTrue();
        assertThat(RuleMatcher.typeMatches("ci.*", "ci")).isFalse();
        assertThat(RuleMatcher.typeMatches("ci.*", "deploy.failed")).isFalse();
    }

    @Test
    @DisplayName("a leading wildcard matches the suffix")
    void leadingWildcard() {
        assertThat(RuleMatcher.typeMatches("*.failed", "ci.failed")).isTrue();
        assertThat(RuleMatcher.typeMatches("*.failed", "ci.completed")).isFalse();
    }

    @Test
    @DisplayName("source and type conditions are both required when both are set")
    void sourceAndType() {
        RoutingRule rule = rule(SOURCE, "ci.*", "{}");
        assertThat(matcher.matches(rule, SOURCE, "ci.completed", payload("{}"))).isTrue();
        assertThat(matcher.matches(rule, OTHER_SOURCE, "ci.completed", payload("{}"))).isFalse();
        assertThat(matcher.matches(rule, SOURCE, "deploy.completed", payload("{}"))).isFalse();
    }

    @Test
    @DisplayName("a disabled rule never matches, whatever the event looks like")
    void disabledRule() {
        RoutingRule rule = new RoutingRule(UUID.randomUUID(), UUID.randomUUID(), "off", 100, false,
                null, null, "{}", TARGET, 1);
        assertThat(matcher.matches(rule, SOURCE, "ci.completed", payload("{}"))).isFalse();
    }

    @Test
    @DisplayName("payload conditions read dotted paths")
    void payloadDottedPath() {
        RoutingRule rule = rule(null, null, "{\"repository.full_name\":\"acme/api\"}");
        assertThat(matcher.matches(rule, SOURCE, "push",
                payload("{\"repository\":{\"full_name\":\"acme/api\"}}"))).isTrue();
        assertThat(matcher.matches(rule, SOURCE, "push",
                payload("{\"repository\":{\"full_name\":\"acme/web\"}}"))).isFalse();
    }

    @Test
    @DisplayName("a missing path is a non-match, not an error")
    void missingPath() {
        RoutingRule rule = rule(null, null, "{\"repository.full_name\":\"acme/api\"}");
        assertThat(matcher.matches(rule, SOURCE, "push", payload("{\"repository\":null}"))).isFalse();
        assertThat(matcher.matches(rule, SOURCE, "push", payload("{}"))).isFalse();
        assertThat(matcher.matches(rule, SOURCE, "push", payload("[]"))).isFalse();
    }

    @Test
    @DisplayName("numbers compare numerically, so 1 and 1.0 are the same value")
    void numericEquality() {
        RoutingRule rule = rule(null, null, "{\"attempt\":1}");
        assertThat(matcher.matches(rule, SOURCE, "deploy", payload("{\"attempt\":1.0}"))).isTrue();
        assertThat(matcher.matches(rule, SOURCE, "deploy", payload("{\"attempt\":2}"))).isFalse();
    }

    @Test
    @DisplayName("a string condition matches a numeric field by its literal text")
    void stringAgainstNumber() {
        RoutingRule rule = rule(null, null, "{\"status\":\"500\"}");
        assertThat(matcher.matches(rule, SOURCE, "deploy", payload("{\"status\":500}"))).isTrue();
    }

    @Test
    @DisplayName("a condition that cannot be parsed never matches everything")
    void invalidCondition() {
        RoutingRule rule = rule(null, null, "{not json");
        RuleMatcher.Match match = matcher.evaluate(rule, SOURCE, "deploy", payload("{}"));
        assertThat(match.matched()).isFalse();
        assertThat(match.reason()).contains("not valid JSON");
    }

    @Test
    @DisplayName("an empty condition object means no payload restriction")
    void emptyCondition() {
        assertThat(matcher.matches(rule(null, null, "{}"), SOURCE, "deploy", payload("{}"))).isTrue();
    }

    @Test
    @DisplayName("the reason says what matched, so it can be shown to a user")
    void reasonExplainsTheMatch() {
        RuleMatcher.Match match = matcher.evaluate(
                rule(null, null, "{\"action\":\"completed\"}"), SOURCE, "ci.completed",
                payload("{\"action\":\"completed\"}"));
        assertThat(match.matched()).isTrue();
        assertThat(match.reason()).contains("action=completed");
    }

    private static RoutingRule rule(UUID sourceId, String eventType, String payloadCondition) {
        return new RoutingRule(UUID.randomUUID(), UUID.randomUUID(), "test", 100, true,
                sourceId, eventType, payloadCondition, TARGET, 1);
    }

    private static JsonNode payload(String json) {
        try {
            return JSON.readTree(json);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
