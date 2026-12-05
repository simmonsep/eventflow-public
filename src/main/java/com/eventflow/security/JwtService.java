package com.eventflow.security;

import com.eventflow.config.EventFlowProperties;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Issues and verifies the bearer tokens the workbench and the management API use.
 *
 * <p>Scope decision: HS256 with one server-held key, no key rotation, no refresh token, no
 * revocation list. That is a deliberate boundary for a single-operator installation — a token is
 * only as long-lived as {@code eventflow.security.token-ttl} (12 hours by default), and rotating the
 * key invalidates everything at once. An asymmetric key with a JWKS endpoint belongs here when
 * there is more than one service validating tokens; there is not.</p>
 *
 * <p>Verification is explicit rather than delegated to a framework: the header must name HS256
 * exactly (so {@code alg: none} is not a path), the signature is compared in constant time, and
 * issuer, expiry and workspace claim are all required.</p>
 */
@Component
public class JwtService {

    private static final Logger log = LoggerFactory.getLogger(JwtService.class);
    private static final String ISSUER = "eventflow";
    private static final String HEADER_JSON = "{\"alg\":\"HS256\",\"typ\":\"JWT\"}";
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();

    private final ObjectMapper json = new ObjectMapper();
    private final Clock clock;
    private final SecretKeySpec key;
    private final Duration ttl;

    public JwtService(EventFlowProperties properties, Clock clock) {
        this.clock = clock;
        String secret = properties.security().jwtSecret();
        if (secret == null || secret.isBlank()) {
            // Derived from the same master key that protects the stored webhook secrets, with a
            // distinct label, so one leaked value does not serve both purposes.
            secret = properties.security().secretKey();
            if (secret == null || secret.isBlank()) {
                secret = "eventflow-development-jwt-key";
                log.warn("No eventflow.security.jwt-secret or secret-key configured; "
                        + "tokens are signed with the development key. Set EVENTFLOW_SECRET_KEY.");
            }
            secret = "eventflow-jwt:" + secret;
        }
        byte[] material;
        try {
            material = MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.UTF_8));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
        this.key = new SecretKeySpec(material, "HmacSHA256");
        this.ttl = properties.security().tokenTtl() == null
                ? Duration.ofHours(12)
                : properties.security().tokenTtl();
    }

    public String issue(String subject, UUID workspaceId, String role) {
        Instant now = clock.instant();
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("iss", ISSUER);
        claims.put("sub", subject);
        claims.put("ws", workspaceId.toString());
        claims.put("role", role);
        claims.put("iat", now.getEpochSecond());
        claims.put("exp", now.plus(ttl).getEpochSecond());
        try {
            String payload = ENCODER.encodeToString(json.writeValueAsBytes(claims));
            String signingInput = ENCODER.encodeToString(HEADER_JSON.getBytes(StandardCharsets.UTF_8))
                    + "." + payload;
            return signingInput + "." + ENCODER.encodeToString(sign(signingInput));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("cannot serialise token claims", e);
        }
    }

    /** @return the claims when the token is well-formed, correctly signed and unexpired */
    public Optional<Claims> verify(String token) {
        if (token == null) {
            return Optional.empty();
        }
        String[] parts = token.split("\\.");
        if (parts.length != 3) {
            return Optional.empty();
        }
        byte[] expected = sign(parts[0] + "." + parts[1]);
        byte[] actual;
        try {
            actual = DECODER.decode(parts[2]);
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
        if (!MessageDigest.isEqual(expected, actual)) {
            return Optional.empty();
        }
        try {
            JsonNode header = json.readTree(DECODER.decode(parts[0]));
            // Pinning the algorithm is what stops "alg":"none" and HS/RS confusion.
            if (!"HS256".equals(header.path("alg").asText())) {
                return Optional.empty();
            }
            JsonNode body = json.readTree(DECODER.decode(parts[1]));
            if (!ISSUER.equals(body.path("iss").asText())) {
                return Optional.empty();
            }
            long expiresAt = body.path("exp").asLong(0);
            if (expiresAt <= clock.instant().getEpochSecond()) {
                return Optional.empty();
            }
            String workspace = body.path("ws").asText(null);
            String subject = body.path("sub").asText(null);
            String role = body.path("role").asText(null);
            if (workspace == null || subject == null || role == null) {
                return Optional.empty();
            }
            return Optional.of(new Claims(subject, UUID.fromString(workspace), role,
                    Instant.ofEpochSecond(expiresAt)));
        } catch (IllegalArgumentException | java.io.IOException e) {
            return Optional.empty();
        }
    }

    public Duration ttl() {
        return ttl;
    }

    private byte[] sign(String signingInput) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            return mac.doFinal(signingInput.getBytes(StandardCharsets.UTF_8));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException("HMAC-SHA256 is not available", e);
        }
    }

    public record Claims(String subject, UUID workspaceId, String role, Instant expiresAt) {
    }
}
