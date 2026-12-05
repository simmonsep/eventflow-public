package com.eventflow.api;

import com.eventflow.security.CallerContext;
import com.eventflow.source.EventSource;
import com.eventflow.source.EventSourceRepository;
import com.eventflow.source.SourceAdapter;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The sources a workspace can receive from.
 *
 * <p>A source can be created here, and the signing secret is returned exactly once, in that
 * response — the same contract as a target. Reads never carry it. Rotating an existing source's
 * secret is deliberately not a one-click action yet: it breaks every sender until they are updated,
 * so it needs its own confirmation flow.</p>
 */
@RestController
@RequestMapping("/api/sources")
public class SourceController {

    private static final SecureRandom RANDOM = new SecureRandom();

    private final EventSourceRepository sources;
    private final WorkspaceResolver workspaces;

    public SourceController(EventSourceRepository sources, WorkspaceResolver workspaces) {
        this.sources = sources;
        this.workspaces = workspaces;
    }

    /**
     * @param dedupWindowHours kept so an existing client keeps working, and stored on the row.
     *     <strong>It does not do anything.</strong> De-duplication is the unique
     *     {@code (workspace, source, idempotency key)} constraint, so it holds for as long as the
     *     event row exists - there is no window to configure. It is reported back rather than
     *     dropped because a viewer that reads it would otherwise see the field vanish; the editor
     *     no longer offers it, and {@code docs/ingress.md} says what actually happens.
     */
    public record SourceView(UUID id, String sourceKey, String name, String adapter, boolean enabled,
                             int timestampToleranceSeconds, int dedupWindowHours,
                             int maxPayloadBytes, boolean secretConfigured, String ingestPath) {
    }

    /**
     * @param dedupWindowHours accepted and persisted for compatibility only; see {@link SourceView}.
     */
    public record CreateRequest(String sourceKey, String name, String adapter,
                                Integer timestampToleranceSeconds, Integer dedupWindowHours,
                                Integer maxPayloadBytes) {
    }

    /** The create response: the view plus the one and only copy of the secret. */
    public record CreatedSource(SourceView source, String secret) {
    }

    @GetMapping
    public List<SourceView> list() {
        return sources.findByWorkspace(workspaces.currentWorkspace()).stream()
                .map(SourceController::view).toList();
    }

    @PostMapping
    public ResponseEntity<?> create(@RequestBody CreateRequest request) {
        CallerContext.require().requireAdmin();
        if (request.sourceKey() == null || request.sourceKey().isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "sourceKey is required"));
        }
        if (sources.existsByKey(request.sourceKey())) {
            // Source keys are global because the ingest path carries only the key.
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("error", "sourceKey already exists"));
        }
        SourceAdapter adapter;
        try {
            adapter = request.adapter() == null || request.adapter().isBlank()
                    ? SourceAdapter.GENERIC
                    : SourceAdapter.valueOf(request.adapter().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", "unknown adapter"));
        }
        String secret = HexFormat.of().formatHex(random(32));
        EventSource source = new EventSource(UUID.randomUUID(), workspaces.currentWorkspace(),
                request.sourceKey(), request.name() == null ? request.sourceKey() : request.name(),
                adapter, secret,
                positive(request.timestampToleranceSeconds(), 300),
                positive(request.dedupWindowHours(), 168),
                positive(request.maxPayloadBytes(), 1_048_576),
                true);
        sources.insert(source);
        return ResponseEntity.status(HttpStatus.CREATED).body(new CreatedSource(view(source), secret));
    }

    private static int positive(Integer value, int fallback) {
        return value == null || value <= 0 ? fallback : value;
    }

    private static byte[] random(int length) {
        byte[] bytes = new byte[length];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    private static SourceView view(EventSource source) {
        return new SourceView(source.id(), source.key(), source.name(), source.adapter().name(),
                source.enabled(), source.timestampToleranceSeconds(), source.dedupWindowHours(),
                source.maxPayloadBytes(), true,
                "/api/v1/ingest/" + source.key());
    }
}

