package com.eventflow.routing;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Evaluates one rule against one event.
 *
 * <p>Everything here is deterministic and side-effect free: the same rule version and the same event
 * always produce the same answer, which is what makes the stored decision auditable. The matcher is
 * also used by the preview endpoint, so "what would this rule do" and "what did it do" cannot drift
 * apart.</p>
 */
@Component
public class RuleMatcher {

    /**
     * Owned here rather than injected: Boot 4 registers Jackson 3 for HTTP conversion, and this
     * class deliberately uses the 2.x document model. Sharing the framework bean would couple the
     * matcher to whichever Jackson version the web layer happens to use.
     */
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final ObjectMapper mapper = MAPPER;

    public RuleMatcher() {
    }

    /** @return the reason the rule matched, or why it did not — always non-null */
    public Match evaluate(RoutingRule rule, UUID sourceId, String eventType, JsonNode payload) {
        if (!rule.enabled()) {
            return Match.no("rule disabled");
        }
        if (rule.matchSourceId() != null && !rule.matchSourceId().equals(sourceId)) {
            return Match.no("source " + sourceId + " is not " + rule.matchSourceId());
        }
        if (!typeMatches(rule.matchEventType(), eventType)) {
            return Match.no("type " + eventType + " does not match " + rule.matchEventType());
        }
        return payloadMatches(rule.matchPayload(), payload);
    }

    public boolean matches(RoutingRule rule, UUID sourceId, String eventType, JsonNode payload) {
        return evaluate(rule, sourceId, eventType, payload).matched();
    }

    /**
     * Type matching supports an exact value, {@code *}, and one trailing or leading wildcard
     * ({@code ci.*}, {@code *.failed}). No general glob: two forms, both trivially explainable.
     */
    static boolean typeMatches(String pattern, String eventType) {
        if (pattern == null || pattern.isBlank() || "*".equals(pattern.trim())) {
            return true;
        }
        String p = pattern.trim();
        String actual = eventType == null ? "" : eventType;
        if (p.endsWith("*")) {
            return actual.startsWith(p.substring(0, p.length() - 1));
        }
        if (p.startsWith("*")) {
            return actual.endsWith(p.substring(1));
        }
        return p.equals(actual);
    }

    private Match payloadMatches(String conditionJson, JsonNode payload) {
        if (conditionJson == null || conditionJson.isBlank()) {
            return Match.yes("no payload condition");
        }
        JsonNode condition;
        try {
            condition = mapper.readTree(conditionJson);
        } catch (JsonProcessingException e) {
            // A rule that cannot be parsed must not silently match everything.
            return Match.no("rule condition is not valid JSON");
        }
        if (condition == null || !condition.isObject() || condition.isEmpty()) {
            return Match.yes("no payload condition");
        }
        Iterator<Map.Entry<String, JsonNode>> fields = condition.fields();
        StringBuilder why = new StringBuilder();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            JsonNode actual = resolve(payload, entry.getKey());
            if (!valueEquals(entry.getValue(), actual)) {
                return Match.no("payload." + entry.getKey() + "=" + text(actual)
                        + " is not " + entry.getValue().asText());
            }
            if (!why.isEmpty()) {
                why.append("; ");
            }
            why.append(entry.getKey()).append('=').append(text(actual));
        }
        return Match.yes("payload " + why);
    }

    /** Dotted path into the payload; missing segments yield null rather than throwing. */
    static JsonNode resolve(JsonNode root, String path) {
        if (root == null) {
            return null;
        }
        JsonNode current = root;
        for (String segment : path.split("\\.")) {
            if (current == null || !current.isObject()) {
                return null;
            }
            current = current.get(segment);
        }
        return current;
    }

    private static boolean valueEquals(JsonNode expected, JsonNode actual) {
        if (expected == null || expected.isNull()) {
            return actual == null || actual.isNull();
        }
        if (actual == null || actual.isNull()) {
            return false;
        }
        if (expected.isNumber() && actual.isNumber()) {
            return expected.decimalValue().compareTo(actual.decimalValue()) == 0;
        }
        if (expected.isBoolean() && actual.isBoolean()) {
            return expected.booleanValue() == actual.booleanValue();
        }
        // A string condition against a number matches on the literal text, which is the useful
        // behaviour for "status": "500" written as a string by hand.
        return expected.asText().equals(actual.asText());
    }

    private static String text(JsonNode node) {
        if (node == null || node.isNull()) {
            return "null";
        }
        return node.asText();
    }

    /** The outcome plus a sentence that can be shown to a user or stored on the decision. */
    public record Match(boolean matched, String reason) {

        public static Match yes(String reason) {
            return new Match(true, reason);
        }

        public static Match no(String reason) {
            return new Match(false, reason);
        }
    }
}
