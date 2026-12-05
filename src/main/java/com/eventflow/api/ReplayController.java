package com.eventflow.api;

import com.eventflow.replay.ReplayService;
import com.eventflow.security.CallerContext;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Replay preview and confirmation.
 *
 * <p>Two calls, never one: the preview is what the operator confirms, and it shows the targets that
 * will be called, whether their URL moved, and which are disabled. Confirming without looking is
 * possible, but it has to be deliberate.</p>
 */
@RestController
@RequestMapping("/api/events/{eventId}")
public class ReplayController {

    private final ReplayService replays;
    private final WorkspaceResolver workspaces;

    public ReplayController(ReplayService replays, WorkspaceResolver workspaces) {
        this.replays = replays;
        this.workspaces = workspaces;
    }

    public record ReplayRequest(String requestedBy, String reason, String idempotencyKey) {
    }

    @GetMapping("/replay-preview")
    public ResponseEntity<?> preview(@PathVariable UUID eventId) {
        UUID workspaceId = workspaces.currentWorkspace();
        if (!replays.ownsEvent(eventId, workspaceId)) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(replays.preview(eventId, workspaceId));
    }

    @PostMapping("/replay")
    public ResponseEntity<?> replay(@PathVariable UUID eventId,
                                    @RequestBody(required = false) ReplayRequest body) {
        var caller = CallerContext.require().requireAdmin();
        UUID workspaceId = caller.workspaceId();
        if (!replays.ownsEvent(eventId, workspaceId)) {
            return ResponseEntity.notFound().build();
        }
        ReplayRequest request = body == null ? new ReplayRequest(null, null, null) : body;
        ReplayService.ReplayPreview preview = replays.preview(eventId, workspaceId);
        if (preview.targets() == 0) {
            // Nothing was routed originally, so there is nothing to replay. Saying so is better
            // than creating an empty batch that looks like a successful operation.
            return ResponseEntity.unprocessableEntity()
                    .body(java.util.Map.of("error", "event was never routed to a target"));
        }
        ReplayService.ReplayResult result = replays.replay(eventId, workspaceId,
                request.requestedBy() == null || request.requestedBy().isBlank()
                        ? caller.subject()
                        : request.requestedBy(),
                request.reason(), request.idempotencyKey());
        return ResponseEntity.ok(result);
    }

    @GetMapping("/replays")
    public java.util.List<ReplayService.ReplayResult> batches(@PathVariable UUID eventId) {
        return replays.batches(eventId, workspaces.currentWorkspace());
    }
}
