package com.eventflow.ingress;

import com.eventflow.source.EventSource;
import com.eventflow.source.SourceAdapter;
import java.time.Instant;
import java.util.Optional;
import org.springframework.http.HttpHeaders;

/**
 * One dialect per adapter. Implementations verify against the raw bytes that were signed and
 * extract the metadata EventFlow promises to retain.
 */
public interface WebhookSignatureVerifier {

    SourceAdapter adapter();

    /**
     * @throws IngestRejectedException when the request is not authentic
     */
    void verify(EventSource source, byte[] body, HttpHeaders headers, Instant now);

    String idempotencyKey(EventSource source, HttpHeaders headers);

    String eventType(EventSource source, HttpHeaders headers);

    default String eventVersion(HttpHeaders headers) {
        return IngressHeaders.first(headers, IngressHeaders.EVENT_VERSION).orElse("1");
    }

    /**
     * Optional. A source that does not send the event's own time leaves it null rather than
     * pretending {@code receivedAt} was when it happened.
     */
    default Optional<Instant> occurredAt(HttpHeaders headers) {
        return IngressHeaders.first(headers, IngressHeaders.OCCURRED_AT).map(value -> {
            try {
                return Instant.parse(value);
            } catch (RuntimeException e) {
                throw IngestRejectedException.badRequest("invalid_occurred_at",
                        "X-EventFlow-Occurred-At must be an ISO-8601 instant");
            }
        });
    }

    default Optional<String> correlationId(HttpHeaders headers) {
        return IngressHeaders.first(headers, IngressHeaders.CORRELATION_ID)
                .map(value -> IngressHeaders.truncate(value, 120));
    }
}
