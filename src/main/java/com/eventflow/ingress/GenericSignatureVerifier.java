package com.eventflow.ingress;

import com.eventflow.common.Hashes;
import com.eventflow.source.EventSource;
import com.eventflow.source.SourceAdapter;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;

/**
 * EventFlow's own dialect, modelled on the timestamped HMAC scheme used by payment webhooks.
 *
 * <pre>
 *   X-EventFlow-Signature: t=1700000000,v1=5f2c...   (hex HMAC-SHA256)
 *   signed bytes:          t + "." + rawRequestBody
 * </pre>
 *
 * <p>The timestamp is inside the signed material, so a captured body cannot be replayed with a
 * fresh timestamp; the tolerance window then bounds how long a captured request stays useful.</p>
 */
@Component
public class GenericSignatureVerifier implements WebhookSignatureVerifier {

    @Override
    public SourceAdapter adapter() {
        return SourceAdapter.GENERIC;
    }

    @Override
    public void verify(EventSource source, byte[] body, HttpHeaders headers, Instant now) {
        String header = IngressHeaders.first(headers, IngressHeaders.SIGNATURE)
                .orElseThrow(() -> IngestRejectedException.unauthorized("missing_signature",
                        "X-EventFlow-Signature is required"));

        Map<String, String> parts = parse(header);
        String timestamp = parts.get("t");
        String signature = parts.get("v1");
        if (timestamp == null || signature == null) {
            throw IngestRejectedException.unauthorized("malformed_signature",
                    "Expected t=<unix seconds>,v1=<hex hmac>");
        }

        long epochSeconds;
        try {
            epochSeconds = Long.parseLong(timestamp);
        } catch (NumberFormatException e) {
            throw IngestRejectedException.unauthorized("malformed_signature", "Signature timestamp is not a number");
        }

        long skew = Math.abs(now.getEpochSecond() - epochSeconds);
        if (skew > source.timestampToleranceSeconds()) {
            throw IngestRejectedException.unauthorized("signature_timestamp_out_of_window",
                    "Timestamp differs from server time by " + skew + "s, tolerance is "
                            + source.timestampToleranceSeconds() + "s");
        }

        byte[] provided = Hashes.parseHexOrNull(signature);
        if (provided == null) {
            throw IngestRejectedException.unauthorized("malformed_signature", "Signature is not valid hex");
        }

        byte[] signedMaterial = concat(Hashes.utf8(timestamp + "."), body);
        byte[] expected = Hashes.hmacSha256(Hashes.utf8(source.signingSecret()), signedMaterial);
        if (!Hashes.constantTimeEquals(expected, provided)) {
            throw IngestRejectedException.unauthorized("signature_mismatch", "Signature does not match the payload");
        }
    }

    @Override
    public String idempotencyKey(EventSource source, HttpHeaders headers) {
        return IngressHeaders.first(headers, IngressHeaders.IDEMPOTENCY_KEY)
                .map(value -> IngressHeaders.truncate(value, 200))
                .orElseThrow(() -> IngestRejectedException.badRequest("missing_idempotency_key",
                        "X-EventFlow-Idempotency-Key is required for generic sources"));
    }

    @Override
    public String eventType(EventSource source, HttpHeaders headers) {
        return IngressHeaders.first(headers, IngressHeaders.EVENT_TYPE)
                .map(value -> IngressHeaders.truncate(value, 120))
                .orElseThrow(() -> IngestRejectedException.badRequest("missing_event_type",
                        "X-EventFlow-Event-Type is required for generic sources"));
    }

    /** Parses {@code t=...,v1=...}; unknown scheme tokens are ignored for forward compatibility. */
    static Map<String, String> parse(String header) {
        Map<String, String> parts = new HashMap<>();
        for (String token : header.split(",")) {
            int eq = token.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            parts.putIfAbsent(token.substring(0, eq).trim(), token.substring(eq + 1).trim());
        }
        return parts;
    }

    private static byte[] concat(byte[] prefix, byte[] body) {
        byte[] joined = new byte[prefix.length + body.length];
        System.arraycopy(prefix, 0, joined, 0, prefix.length);
        System.arraycopy(body, 0, joined, prefix.length, body.length);
        return joined;
    }
}
