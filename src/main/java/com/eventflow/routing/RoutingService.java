package com.eventflow.routing;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Turns one accepted event into delivery rows.
 *
 * <p>The whole method is one transaction, and the first statement is the one that decides whether
 * this call is the routing pass or a redelivery: {@code routing_run} has the event id as its primary
 * key, so a second consumer for the same event inserts nothing and returns
 * {@code alreadyRouted=true} instead of creating a second set of deliveries. That is cheaper and
 * more obvious than locking, and it holds across instances because it is a database constraint.</p>
 *
 * <p>Rules are read inside the same transaction, so the version that decides is the version that
 * was committed before this event was routed. An edit that lands afterwards applies to the next
 * event, which is exactly the "already accepted but not yet routed" boundary the brief asks to be
 * made explicit.</p>
 */
@Service
public class RoutingService {

    private static final Logger log = LoggerFactory.getLogger(RoutingService.class);

    private final JdbcTemplate jdbc;
    private final RoutingRuleRepository rules;
    private final RuleMatcher matcher;

    public RoutingService(JdbcTemplate jdbc, RoutingRuleRepository rules, RuleMatcher matcher) {
        this.jdbc = jdbc;
        this.rules = rules;
        this.matcher = matcher;
    }

    @Transactional
    public RoutingOutcome route(UUID eventId, UUID workspaceId, UUID sourceId,
                                String eventType, JsonNode payload) {
        int claimed = jdbc.update("""
                insert into routing_run (event_id, rules_evaluated, matched_count)
                values (?, 0, 0)
                on conflict (event_id) do nothing
                """, eventId);
        if (claimed == 0) {
            return new RoutingOutcome(eventId, 0, 0, 0, true);
        }

        // Only the rules of the event's own workspace. The preview has always been scoped this way,
        // and a preview that disagrees with the pass it claims to predict is worse than no preview:
        // it is a rule editor that says "this will match" and then does not, or the reverse.
        List<RoutingRule> active = rules.findActiveByWorkspace(workspaceId);
        List<UUID> matchedRules = new ArrayList<>();
        // Several rules may aim at the same target; the delivery is per target, the decisions are
        // per rule. Keeping both is what lets the timeline say "two rules wanted this, we called
        // the receiver once".
        Map<UUID, UUID> firstDecisionPerTarget = new LinkedHashMap<>();
        Map<UUID, String> targetUrlSnapshot = new LinkedHashMap<>();

        for (RoutingRule rule : active) {
            RuleMatcher.Match match = matcher.evaluate(rule, sourceId, eventType, payload);
            if (!match.matched()) {
                continue;
            }
            UUID decisionId = UUID.randomUUID();
            String url = jdbc.queryForObject(
                    "select url from delivery_target where id = ?", String.class, rule.targetId());
            jdbc.update("""
                    insert into route_decision (id, workspace_id, event_id, rule_id, rule_version,
                                                target_id, target_url_snapshot, reason)
                    values (?, ?, ?, ?, ?, ?, ?, ?)
                    on conflict (event_id, rule_id) do nothing
                    """,
                    decisionId, workspaceId, eventId, rule.id(), rule.version(), rule.targetId(),
                    url, rule.describe() + " matched: " + match.reason());
            matchedRules.add(rule.id());
            firstDecisionPerTarget.putIfAbsent(rule.targetId(), decisionId);
            targetUrlSnapshot.putIfAbsent(rule.targetId(), url);
        }

        int deliveries = 0;
        for (Map.Entry<UUID, UUID> entry : firstDecisionPerTarget.entrySet()) {
            deliveries += jdbc.update("""
                    insert into delivery (id, workspace_id, event_id, target_id, route_decision_id)
                    values (?, ?, ?, ?, ?)
                    on conflict (event_id, target_id) where replay_batch_id is null do nothing
                    """,
                    UUID.randomUUID(), workspaceId, eventId, entry.getKey(), entry.getValue());
        }

        jdbc.update("""
                update routing_run set rules_evaluated = ?, matched_count = ? where event_id = ?
                """, active.size(), matchedRules.size(), eventId);
        if (!matchedRules.isEmpty()) {
            // No matching rule is a real, queryable state: the event stays ACCEPTED on purpose.
            jdbc.update("update accepted_event set status = 'ROUTED' where id = ?", eventId);
        }

        log.debug("routed event {} rules={} matched={} deliveries={}",
                eventId, active.size(), matchedRules.size(), deliveries);
        return new RoutingOutcome(eventId, active.size(), matchedRules.size(), deliveries, false);
    }

    /**
     * @param alreadyRouted true when another consumer had already routed this event; the other
     *                      counts are then zero because nothing was written
     */
    public record RoutingOutcome(
            UUID eventId,
            int rulesEvaluated,
            int rulesMatched,
            int deliveriesCreated,
            boolean alreadyRouted) {
    }
}
