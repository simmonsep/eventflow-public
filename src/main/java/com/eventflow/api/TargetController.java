package com.eventflow.api;

import com.eventflow.delivery.DeliveryTarget;
import com.eventflow.delivery.DeliveryTargetRepository;
import com.eventflow.delivery.OutboundPolicy;
import com.eventflow.security.CallerContext;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Delivery targets: the things EventFlow calls.
 *
 * <p>The signing secret is returned exactly once, from the create call, and never again. Every read
 * returns a flag instead, so a leaked log line or a screenshot cannot leak a credential.</p>
 *
 * <p>The URL is checked against the outbound policy at creation time, not only at delivery time. A
 * target configured as {@code http://} or as a private address is a configuration mistake the
 * operator can fix immediately; discovering it on the first real event is worse.</p>
 */
@RestController
@RequestMapping("/api/targets")
public class TargetController {

    private static final SecureRandom RANDOM = new SecureRandom();

    private final DeliveryTargetRepository targets;
    private final OutboundPolicy outbound;
    private final WorkspaceResolver workspaces;

    public TargetController(DeliveryTargetRepository targets, OutboundPolicy outbound,
                            WorkspaceResolver workspaces) {
        this.targets = targets;
        this.outbound = outbound;
        this.workspaces = workspaces;
    }

    public record CreateRequest(String targetKey, String name, String url, String kind,
                                Integer maxConcurrency, Integer timeoutMs, Integer maxAttempts,
                                String secret, String authHeaderName, String authHeaderValue,
                                String bodyMode) {
    }

    public record TargetView(UUID id, String targetKey, String name, String kind, String url,
                             boolean enabled, int maxConcurrency, int timeoutMs, int maxAttempts,
                             String secret, String authHeaderName, String bodyMode) {
    }

    /**
     * Header names that would break the request rather than authenticate it. {@code Content-Length}
     * and {@code Host} are set by the client; {@code X-EventFlow-*} carries the signature the
     * receiver is supposed to verify, and letting a target overwrite it would turn a verified
     * delivery into an unverifiable one.
     */
    private static final java.util.Set<String> FORBIDDEN_HEADERS = java.util.Set.of(
            "host", "content-length", "connection", "transfer-encoding", "upgrade", "expect");

    private static boolean isForbiddenHeader(String name) {
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        return FORBIDDEN_HEADERS.contains(lower) || lower.startsWith("x-eventflow-");
    }

    @PostMapping
    public ResponseEntity<?> create(@RequestBody CreateRequest request) {
        CallerContext.require().requireAdmin();
        if (request.targetKey() == null || request.targetKey().isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "targetKey is required"));
        }
        if (request.url() == null || request.url().isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "url is required"));
        }
        try {
            outbound.requireAllowed(request.url());
        } catch (OutboundPolicy.BlockedException e) {
            return ResponseEntity.badRequest()
                    .body(Map.of("error", "url is not an allowed destination", "detail", e.getMessage()));
        }
        UUID workspaceId = workspaces.currentWorkspace();
        if (targets.findByKey(workspaceId, request.targetKey()).isPresent()) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("error", "targetKey already exists"));
        }
        String authHeaderName = request.authHeaderName() == null ? null : request.authHeaderName().trim();
        String authHeaderValue = request.authHeaderValue();
        if ((authHeaderName == null) != (authHeaderValue == null || authHeaderValue.isBlank())) {
            return ResponseEntity.badRequest().body(Map.of(
                    "error", "authHeaderName and authHeaderValue must be given together"));
        }
        if (authHeaderName != null) {
            if (!authHeaderName.matches("[A-Za-z0-9-]{1,64}") || isForbiddenHeader(authHeaderName)) {
                return ResponseEntity.badRequest().body(Map.of(
                        "error", "authHeaderName is not usable",
                        "detail", "1-64 characters of A-Z a-z 0-9 '-', and not one the client owns"));
            }
            if (authHeaderValue.length() > 4096 || authHeaderValue.contains("\n")
                    || authHeaderValue.contains("\r")) {
                return ResponseEntity.badRequest().body(Map.of(
                        "error", "authHeaderValue must be a single line of at most 4096 characters"));
            }
        } else {
            authHeaderValue = null;
        }
        String bodyMode = request.bodyMode() == null || request.bodyMode().isBlank()
                ? "ENVELOPE"
                : request.bodyMode().trim().toUpperCase(java.util.Locale.ROOT);
        if (!bodyMode.equals("ENVELOPE") && !bodyMode.equals("PAYLOAD")) {
            return ResponseEntity.badRequest().body(Map.of(
                    "error", "bodyMode must be ENVELOPE or PAYLOAD"));
        }
        boolean generated = request.secret() == null || request.secret().isBlank();
        String secret = generated ? HexFormat.of().formatHex(random(32)) : request.secret();
        UUID id = UUID.randomUUID();
        targets.insert(id, workspaceId, request.targetKey(),
                request.name() == null ? request.targetKey() : request.name(),
                request.kind() == null ? "HTTP" : request.kind(),
                request.url(), secret, authHeaderName, authHeaderValue, bodyMode,
                orDefault(request.maxConcurrency(), 4),
                orDefault(request.timeoutMs(), 5000),
                orDefault(request.maxAttempts(), 5));
        // Only the create response carries the secret; it is shown once and then unrecoverable.
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(new TargetView(id, request.targetKey(), request.name(), request.kind(),
                        request.url(), true, orDefault(request.maxConcurrency(), 4),
                        orDefault(request.timeoutMs(), 5000), orDefault(request.maxAttempts(), 5),
                        secret, authHeaderName, bodyMode));
    }

    @GetMapping
    public List<TargetView> list() {
        return targets.findByWorkspace(workspaces.currentWorkspace()).stream()
                .map(TargetController::view).toList();
    }

    @PostMapping("/{targetKey}/enabled")
    public ResponseEntity<?> setEnabled(@PathVariable String targetKey,
                                        @RequestBody Map<String, Boolean> body) {
        CallerContext.require().requireAdmin();
        boolean enabled = Boolean.TRUE.equals(body.get("enabled"));
        if (!targets.setEnabled(workspaces.currentWorkspace(), targetKey, enabled)) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(Map.of("targetKey", targetKey, "enabled", enabled));
    }

    private static TargetView view(DeliveryTarget target) {
        // secret=null on every read: the column is write-only from the API's point of view. The
        // header *name* is safe to show - an operator needs to know a target authenticates - but its
        // value never leaves the server.
        return new TargetView(target.id(), target.targetKey(), target.name(), target.kind(),
                target.url(), target.enabled(), target.maxConcurrency(), target.timeoutMs(),
                target.maxAttempts(), null, target.authHeaderName(), target.bodyMode());
    }

    private static int orDefault(Integer value, int fallback) {
        return value == null || value <= 0 ? fallback : value;
    }

    private static byte[] random(int length) {
        byte[] bytes = new byte[length];
        RANDOM.nextBytes(bytes);
        return bytes;
    }
}
