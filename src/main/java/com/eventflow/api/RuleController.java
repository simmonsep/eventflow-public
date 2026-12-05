package com.eventflow.api;

import com.eventflow.delivery.DeliveryTarget;
import com.eventflow.delivery.DeliveryTargetRepository;
import com.eventflow.routing.RoutingRule;
import com.eventflow.routing.RoutingRuleRepository;
import com.eventflow.routing.RuleMatcher;
import com.eventflow.security.CallerContext;
import com.eventflow.source.EventSource;
import com.eventflow.source.EventSourceRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Routing rules, plus the preview that answers "what would these rules do to this event".
 *
 * <p>The preview runs the same {@link RuleMatcher} the consumer runs, against the same stored rule
 * rows. It is not a reimplementation, so a rule that previews as matching will match when the event
 * actually arrives — unless the rule changes in between, which is why the response carries the
 * version it used.</p>
 */
@RestController
@RequestMapping("/api/rules")
public class RuleController {

    private final RoutingRuleRepository rules;
    private final DeliveryTargetRepository targets;
    private final EventSourceRepository sources;
    private final RuleMatcher matcher;
    private final WorkspaceResolver workspaces;
    /** Jackson 2 on purpose; see {@link RuleMatcher} for why the framework bean is not injected. */
    private final ObjectMapper json = new ObjectMapper();

    public RuleController(RoutingRuleRepository rules, DeliveryTargetRepository targets,
                          EventSourceRepository sources, RuleMatcher matcher,
                          WorkspaceResolver workspaces) {
        this.rules = rules;
        this.targets = targets;
        this.sources = sources;
        this.matcher = matcher;
        this.workspaces = workspaces;
    }

    public record RuleRequest(String name, Integer priority, Boolean enabled, UUID matchSourceId,
                              String matchEventType, Map<String, Object> matchPayload,
                              String targetKey) {
    }

    public record RuleView(UUID id, String name, int priority, boolean enabled, UUID matchSourceId,
                           String matchEventType, String matchPayload, String targetKey,
                           int version) {
    }

    /**
     * The sample event. {@code payload} is bound as a plain object rather than a
     * {@link JsonNode}: the MVC converter is Jackson 3 and cannot construct this project's Jackson 2
     * document model, so declaring it as a node here made every preview with a payload a 500 before
     * the method was ever entered. {@link #preview} converts it at the boundary instead, with the
     * same mapper the matcher uses.
     */
    public record PreviewRequest(String sourceKey, String eventType, Object payload) {
    }

    public record PreviewRow(UUID ruleId, String rule, int version, String targetKey,
                             boolean matched, String reason) {
    }

    @PostMapping
    public ResponseEntity<?> create(@RequestBody RuleRequest request) throws JsonProcessingException {
        CallerContext.require().requireAdmin();
        UUID workspaceId = workspaces.currentWorkspace();
        Optional<DeliveryTarget> target = request.targetKey() == null
                ? Optional.empty()
                : targets.findByKey(workspaceId, request.targetKey());
        if (target.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("error", "unknown targetKey"));
        }
        if (!ownsSource(workspaceId, request.matchSourceId())) {
            // Same body whether the source belongs to somebody else or does not exist: a rule
            // editor is not allowed to become a way to probe another workspace's source ids.
            return ResponseEntity.badRequest().body(Map.of("error", "unknown matchSourceId"));
        }
        UUID id = UUID.randomUUID();
        rules.insert(id, workspaceId,
                request.name() == null ? "rule" : request.name(),
                request.priority() == null ? 100 : request.priority(),
                request.matchSourceId(),
                blankToNull(request.matchEventType()),
                payloadJson(request.matchPayload()),
                target.get().id());
        return ResponseEntity.ok(rules.findById(workspaceId, id)
                .map(rule -> view(rule, target.get().targetKey())).orElseThrow());
    }

    @GetMapping
    public List<RuleView> list() {
        UUID workspaceId = workspaces.currentWorkspace();
        Map<UUID, String> targetKeys = new HashMap<>();
        for (DeliveryTarget target : targets.findByWorkspace(workspaceId)) {
            targetKeys.put(target.id(), target.targetKey());
        }
        return rules.findByWorkspace(workspaceId).stream()
                .map(rule -> view(rule, targetKeys.get(rule.targetId()))).toList();
    }

    @PutMapping("/{id}")
    public ResponseEntity<?> update(@PathVariable UUID id, @RequestBody RuleRequest request)
            throws JsonProcessingException {
        CallerContext.require().requireAdmin();
        UUID workspaceId = workspaces.currentWorkspace();
        Optional<DeliveryTarget> target = request.targetKey() == null
                ? Optional.empty()
                : targets.findByKey(workspaceId, request.targetKey());
        if (target.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("error", "unknown targetKey"));
        }
        if (!ownsSource(workspaceId, request.matchSourceId())) {
            return ResponseEntity.badRequest().body(Map.of("error", "unknown matchSourceId"));
        }
        Optional<Integer> version = rules.update(workspaceId, id,
                request.name() == null ? "rule" : request.name(),
                request.priority() == null ? 100 : request.priority(),
                request.enabled() == null || request.enabled(),
                request.matchSourceId(),
                blankToNull(request.matchEventType()),
                payloadJson(request.matchPayload()),
                target.get().id());
        if (version.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(Map.of("id", id, "version", version.get()));
    }

    @PostMapping("/preview")
    public ResponseEntity<?> preview(@RequestBody PreviewRequest request) {
        UUID workspaceId = workspaces.currentWorkspace();
        Optional<UUID> sourceId = Optional.empty();
        if (request.sourceKey() != null) {
            // A source key that belongs to another workspace must look exactly like one that does
            // not exist, otherwise the preview becomes a key oracle.
            sourceId = sources.findByKey(request.sourceKey())
                    .filter(source -> workspaceId.equals(source.workspaceId()))
                    .map(EventSource::id);
            if (sourceId.isEmpty()) {
                return ResponseEntity.badRequest().body(Map.of("error", "unknown sourceKey"));
            }
        }
        // Jackson 3 read the sample, the matcher reads Jackson 2: convert here, once, rather than
        // letting three different versions of "what is this JSON" meet inside the comparison.
        JsonNode sample = request.payload() == null ? null : json.valueToTree(request.payload());
        Map<UUID, String> targetKeys = new HashMap<>();
        for (DeliveryTarget target : targets.findByWorkspace(workspaceId)) {
            targetKeys.put(target.id(), target.targetKey());
        }
        List<PreviewRow> rows = new ArrayList<>();
        for (RoutingRule rule : rules.findActiveByWorkspace(workspaceId)) {
            RuleMatcher.Match match = matcher.evaluate(rule,
                    sourceId.orElse(null), request.eventType(), sample);
            rows.add(new PreviewRow(rule.id(), rule.name(), rule.version(),
                    targetKeys.getOrDefault(rule.targetId(), "(missing)"),
                    match.matched(), match.reason()));
        }
        long matched = rows.stream().filter(PreviewRow::matched).count();
        return ResponseEntity.ok(Map.of(
                "rulesEvaluated", rows.size(),
                "rulesMatched", matched,
                "targets", rows.stream().filter(PreviewRow::matched).map(PreviewRow::targetKey)
                        .distinct().toList(),
                "rows", rows));
    }

    private String payloadJson(Map<String, Object> payload) throws JsonProcessingException {
        if (payload == null || payload.isEmpty()) {
            return "{}";
        }
        return json.writeValueAsString(payload);
    }

    /**
     * Whether the rule may name this source. A {@code null} source means "any source" and is always
     * allowed; an id that is not in the caller's workspace is refused.
     *
     * <p>Reuses the workspace listing rather than adding a lookup: a workspace has a handful of
     * sources, and one query that cannot drift from the rest of the read path is worth more than a
     * second one that can.</p>
     */
    private boolean ownsSource(UUID workspaceId, UUID sourceId) {
        if (sourceId == null) {
            return true;
        }
        return sources.findByWorkspace(workspaceId).stream()
                .anyMatch(source -> sourceId.equals(source.id()));
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static RuleView view(RoutingRule rule, String targetKey) {
        return new RuleView(rule.id(), rule.name(), rule.priority(), rule.enabled(),
                rule.matchSourceId(), rule.matchEventType(), rule.matchPayload(), targetKey,
                rule.version());
    }
}
