package com.eventflow.routing;

import java.util.UUID;

/**
 * A routing rule as it is evaluated.
 *
 * <p>{@code matchPayload} is the limited condition form the brief asks for: a JSON object of
 * dotted-path to expected value, matched by equality. It is not an expression language on purpose —
 * anything richer belongs in code, where it can be tested and versioned.</p>
 */
public record RoutingRule(
        UUID id,
        UUID workspaceId,
        String name,
        int priority,
        boolean enabled,
        UUID matchSourceId,
        String matchEventType,
        String matchPayload,
        UUID targetId,
        int version) {

    /** Human-readable summary of the conditions, stored on the decision as the "why". */
    public String describe() {
        StringBuilder text = new StringBuilder("rule ").append(name).append(" v").append(version);
        if (matchSourceId != null) {
            text.append(", source=").append(matchSourceId);
        }
        if (matchEventType != null && !matchEventType.isBlank()) {
            text.append(", type=").append(matchEventType);
        }
        if (matchPayload != null && !matchPayload.isBlank() && !"{}".equals(matchPayload.trim())) {
            text.append(", payload=").append(matchPayload);
        }
        return text.toString();
    }
}
