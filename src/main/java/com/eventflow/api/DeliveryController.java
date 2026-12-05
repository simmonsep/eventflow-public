package com.eventflow.api;

import com.eventflow.delivery.DeliveryAttemptRepository;
import com.eventflow.delivery.DeliveryRepository;
import com.eventflow.delivery.DeliveryRetryService;
import com.eventflow.security.CallerContext;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Delivery records: what happened, why, and how to try again.
 *
 * <p>The timeline is the product here. A user who sees "failed" needs the attempts, the codes and the
 * next attempt time in one response, not three round trips.</p>
 *
 * <p>Every read is scoped to the caller's workspace. A delivery id that belongs to another workspace
 * is answered as missing, so the endpoint cannot be used to enumerate other tenants' deliveries.</p>
 */
@RestController
@RequestMapping("/api")
public class DeliveryController {

    private final DeliveryRepository deliveries;
    private final DeliveryAttemptRepository attempts;
    private final DeliveryRetryService retries;
    private final WorkspaceResolver workspaces;

    public DeliveryController(DeliveryRepository deliveries, DeliveryAttemptRepository attempts,
                              DeliveryRetryService retries, WorkspaceResolver workspaces) {
        this.deliveries = deliveries;
        this.attempts = attempts;
        this.retries = retries;
        this.workspaces = workspaces;
    }

    public record RetryRequest(String operator, String reason) {
    }

    @GetMapping("/deliveries/{id}")
    public ResponseEntity<?> detail(@PathVariable UUID id) {
        UUID workspaceId = workspaces.currentWorkspace();
        return deliveries.findView(id, workspaceId)
                .<ResponseEntity<?>>map(view -> ResponseEntity.ok(Map.of(
                        "delivery", view,
                        "attempts", attempts.findByDelivery(id),
                        "manualRetries", retries.history(id, workspaceId))))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    @GetMapping("/events/{eventId}/deliveries")
    public List<DeliveryRepository.DeliveryView> forEvent(@PathVariable UUID eventId) {
        return deliveries.findByEvent(eventId, workspaces.currentWorkspace());
    }

    /**
     * Reopens a failed delivery for one more attempt.
     *
     * <p>409 rather than 200 when the delivery is not in a terminal state: an operator who clicks
     * retry on something that is still running should be told, not silently ignored. The operator is
     * the authenticated subject unless the body overrides it, so the audit row always has a name.</p>
     */
    @PostMapping("/deliveries/{id}/retry")
    public ResponseEntity<?> retry(@PathVariable UUID id, @RequestBody(required = false) RetryRequest body) {
        var caller = CallerContext.require().requireAdmin();
        RetryRequest request = body == null ? new RetryRequest(null, null) : body;
        String operator = request.operator() == null || request.operator().isBlank()
                ? caller.subject()
                : request.operator();
        return retries.retry(id, caller.workspaceId(), operator, request.reason())
                .<ResponseEntity<?>>map(round -> ResponseEntity.ok(Map.of(
                        "deliveryId", id,
                        "round", round,
                        // The id is stable across retries; that is what receivers dedupe on.
                        "deliveryIdUnchanged", true)))
                .orElseGet(() -> ResponseEntity.status(org.springframework.http.HttpStatus.CONFLICT)
                        .body(Map.of("error", "delivery is not in a failed state")));
    }
}
