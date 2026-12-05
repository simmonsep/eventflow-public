package com.eventflow.ingress;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.eventflow.common.Hashes;
import com.eventflow.source.EventSource;
import com.eventflow.source.SourceAdapter;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;

/**
 * The signature check is the only thing standing between the internet and the event table, so it is
 * tested against every way it can be wrong rather than only the happy path.
 */
class SignatureVerificationTest {

    private static final String SECRET = "test-secret-please-ignore";
    private static final byte[] BODY = "{\"action\":\"completed\"}".getBytes(StandardCharsets.UTF_8);
    private static final Instant NOW = Instant.parse("2026-12-03T08:00:00Z");

    private final GenericSignatureVerifier generic = new GenericSignatureVerifier();
    private final GitHubSignatureVerifier github = new GitHubSignatureVerifier();

    private static EventSource source(SourceAdapter adapter, int tolerance) {
        return new EventSource(UUID.randomUUID(), UUID.randomUUID(), "src", "Source", adapter,
                SECRET, tolerance, 168, 1048576, true);
    }

    private static HttpHeaders genericHeaders(String timestamp, String hex) {
        HttpHeaders headers = new HttpHeaders();
        headers.add(IngressHeaders.SIGNATURE, "t=" + timestamp + ",v1=" + hex);
        return headers;
    }

    private static String sign(String timestamp, byte[] body) {
        return Hashes.hmacSha256Hex(Hashes.utf8(SECRET), concat(timestamp + ".", body));
    }

    private static byte[] concat(String prefix, byte[] body) {
        byte[] head = prefix.getBytes(StandardCharsets.UTF_8);
        byte[] joined = new byte[head.length + body.length];
        System.arraycopy(head, 0, joined, 0, head.length);
        System.arraycopy(body, 0, joined, head.length, body.length);
        return joined;
    }

    @Test
    @DisplayName("generic: a correctly signed request passes")
    void genericAcceptsValidSignature() {
        String timestamp = String.valueOf(NOW.getEpochSecond());
        generic.verify(source(SourceAdapter.GENERIC, 300), BODY,
                genericHeaders(timestamp, sign(timestamp, BODY)), NOW);
    }

    @Test
    @DisplayName("generic: a modified body is rejected even with a valid timestamp")
    void genericRejectsTamperedBody() {
        String timestamp = String.valueOf(NOW.getEpochSecond());
        String signature = sign(timestamp, BODY);
        byte[] tampered = "{\"action\":\"deleted\"}".getBytes(StandardCharsets.UTF_8);

        assertThatThrownBy(() -> generic.verify(source(SourceAdapter.GENERIC, 300), tampered,
                genericHeaders(timestamp, signature), NOW))
                .isInstanceOf(IngestRejectedException.class)
                .extracting(e -> ((IngestRejectedException) e).code())
                .isEqualTo("signature_mismatch");
    }

    @Test
    @DisplayName("generic: a timestamp outside the tolerance window is rejected")
    void genericRejectsStaleTimestamp() {
        String timestamp = String.valueOf(NOW.minusSeconds(301).getEpochSecond());
        String signature = sign(timestamp, BODY);

        assertThatThrownBy(() -> generic.verify(source(SourceAdapter.GENERIC, 300), BODY,
                genericHeaders(timestamp, signature), NOW))
                .isInstanceOf(IngestRejectedException.class)
                .extracting(e -> ((IngestRejectedException) e).code())
                .isEqualTo("signature_timestamp_out_of_window");
    }

    @Test
    @DisplayName("generic: a signature from another source's secret is rejected")
    void genericRejectsForeignSecret() {
        String timestamp = String.valueOf(NOW.getEpochSecond());
        String foreign = Hashes.hmacSha256Hex(Hashes.utf8("another-secret"),
                concat(timestamp + ".", BODY));

        assertThatThrownBy(() -> generic.verify(source(SourceAdapter.GENERIC, 300), BODY,
                genericHeaders(timestamp, foreign), NOW))
                .isInstanceOf(IngestRejectedException.class)
                .extracting(e -> ((IngestRejectedException) e).code())
                .isEqualTo("signature_mismatch");
    }

    @Test
    @DisplayName("generic: a missing header is a 401, not a 500")
    void genericRejectsMissingHeader() {
        assertThatThrownBy(() -> generic.verify(source(SourceAdapter.GENERIC, 300), BODY,
                new HttpHeaders(), NOW))
                .isInstanceOf(IngestRejectedException.class)
                .extracting(e -> ((IngestRejectedException) e).code())
                .isEqualTo("missing_signature");
    }

    @Test
    @DisplayName("generic: a malformed header is rejected without parsing the body")
    void genericRejectsMalformedHeader() {
        HttpHeaders headers = new HttpHeaders();
        headers.add(IngressHeaders.SIGNATURE, "garbage");

        assertThatThrownBy(() -> generic.verify(source(SourceAdapter.GENERIC, 300), BODY, headers, NOW))
                .isInstanceOf(IngestRejectedException.class)
                .extracting(e -> ((IngestRejectedException) e).code())
                .isEqualTo("malformed_signature");
    }

    @Test
    @DisplayName("github: sha256= signature over the raw body passes")
    void githubAcceptsValidSignature() {
        String hex = Hashes.hmacSha256Hex(Hashes.utf8(SECRET), BODY);
        HttpHeaders headers = new HttpHeaders();
        headers.add(IngressHeaders.GITHUB_SIGNATURE, "sha256=" + hex);

        github.verify(source(SourceAdapter.GITHUB, 300), BODY, headers, NOW);
    }

    @Test
    @DisplayName("github: sha1-prefixed signatures are not accepted as sha256")
    void githubRejectsOtherScheme() {
        String hex = Hashes.hmacSha256Hex(Hashes.utf8(SECRET), BODY);
        HttpHeaders headers = new HttpHeaders();
        headers.add(IngressHeaders.GITHUB_SIGNATURE, "sha1=" + hex);

        assertThatThrownBy(() -> github.verify(source(SourceAdapter.GITHUB, 300), BODY, headers, NOW))
                .isInstanceOf(IngestRejectedException.class)
                .extracting(e -> ((IngestRejectedException) e).code())
                .isEqualTo("malformed_signature");
    }

    @Test
    @DisplayName("github: a delivery id is required as the idempotency key")
    void githubRequiresDeliveryId() {
        assertThatThrownBy(() -> github.idempotencyKey(source(SourceAdapter.GITHUB, 300), new HttpHeaders()))
                .isInstanceOf(IngestRejectedException.class)
                .extracting(e -> ((IngestRejectedException) e).code())
                .isEqualTo("missing_idempotency_key");
    }

    @Test
    @DisplayName("digest covers the exact bytes: whitespace changes the digest")
    void digestIsByteExact() {
        byte[] compact = "{\"a\":1}".getBytes(StandardCharsets.UTF_8);
        byte[] spaced = "{ \"a\": 1 }".getBytes(StandardCharsets.UTF_8);

        assertThat(Hashes.sha256Hex(compact)).isNotEqualTo(Hashes.sha256Hex(spaced));
        assertThat(Hashes.sha256Hex(compact)).hasSize(64);
    }
}
