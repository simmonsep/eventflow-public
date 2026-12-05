package com.eventflow.ingress;

import com.eventflow.common.Hashes;
import com.eventflow.source.EventSource;
import com.eventflow.source.SourceAdapter;
import java.time.Instant;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;

/**
 * GitHub's dialect: {@code X-Hub-Signature-256: sha256=<hex hmac of the raw body>}.
 *
 * <p>GitHub sends no timestamp, so there is no time window to enforce; replay is bounded by the
 * {@code X-GitHub-Delivery} id being used as the idempotency key instead. GitHub also does not
 * retry a failed delivery automatically, which is why the failure path is documented in
 * docs/api-ingress.md rather than promised as automatic.</p>
 */
@Component
public class GitHubSignatureVerifier implements WebhookSignatureVerifier {

    private static final String PREFIX = "sha256=";

    @Override
    public SourceAdapter adapter() {
        return SourceAdapter.GITHUB;
    }

    @Override
    public void verify(EventSource source, byte[] body, HttpHeaders headers, Instant now) {
        String header = IngressHeaders.first(headers, IngressHeaders.GITHUB_SIGNATURE)
                .orElseThrow(() -> IngestRejectedException.unauthorized("missing_signature",
                        "X-Hub-Signature-256 is required"));

        if (!header.startsWith(PREFIX)) {
            throw IngestRejectedException.unauthorized("malformed_signature",
                    "Only the sha256 signature scheme is accepted");
        }

        byte[] provided = Hashes.parseHexOrNull(header.substring(PREFIX.length()));
        if (provided == null) {
            throw IngestRejectedException.unauthorized("malformed_signature", "Signature is not valid hex");
        }

        byte[] expected = Hashes.hmacSha256(Hashes.utf8(source.signingSecret()), body);
        if (!Hashes.constantTimeEquals(expected, provided)) {
            throw IngestRejectedException.unauthorized("signature_mismatch", "Signature does not match the payload");
        }
    }

    @Override
    public String idempotencyKey(EventSource source, HttpHeaders headers) {
        // The delivery id is GitHub's own replay identity; fall back to the explicit header so the
        // adapter can also be driven by a replay tool that reproduces a delivery.
        return IngressHeaders.first(headers, IngressHeaders.GITHUB_DELIVERY)
                .or(() -> IngressHeaders.first(headers, IngressHeaders.IDEMPOTENCY_KEY))
                .map(value -> IngressHeaders.truncate(value, 200))
                .orElseThrow(() -> IngestRejectedException.badRequest("missing_idempotency_key",
                        "X-GitHub-Delivery is required for GitHub sources"));
    }

    @Override
    public String eventType(EventSource source, HttpHeaders headers) {
        return IngressHeaders.first(headers, IngressHeaders.GITHUB_EVENT)
                .map(value -> IngressHeaders.truncate(value, 120))
                .orElseThrow(() -> IngestRejectedException.badRequest("missing_event_type",
                        "X-GitHub-Event is required for GitHub sources"));
    }

    @Override
    public java.util.Optional<String> correlationId(HttpHeaders headers) {
        return IngressHeaders.first(headers, IngressHeaders.GITHUB_DELIVERY)
                .map(value -> IngressHeaders.truncate(value, 120));
    }
}
