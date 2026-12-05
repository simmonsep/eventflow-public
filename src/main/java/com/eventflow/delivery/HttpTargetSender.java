package com.eventflow.delivery;

import com.eventflow.common.Hashes;
import com.eventflow.common.Json;
import com.eventflow.config.EventFlowProperties;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Posts an event to an HTTP target.
 *
 * <p>The request carries a stable {@code deliveryId}, which is what lets a receiver deduplicate when
 * a retry arrives after it already processed the first attempt — the HTTP response may be lost while
 * the side effect happened. The body is signed with the target's secret over
 * {@code timestamp.body}, the same shape the ingress verifies on the way in.</p>
 *
 * <p>Redirects are never followed: the outbound policy checked the URL it was given, not the one a
 * receiver could redirect to.</p>
 */
@Component
public class HttpTargetSender implements TargetSender {

    private static final Logger log = LoggerFactory.getLogger(HttpTargetSender.class);

    private final OutboundPolicy policy;
    private final EventFlowProperties.Outbound config;
    private final HttpClient client;

    public HttpTargetSender(OutboundPolicy policy, EventFlowProperties properties) {
        this.policy = policy;
        this.config = properties.outbound();
        this.client = HttpClient.newBuilder()
                .connectTimeout(config.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    @Override
    public SendOutcome send(DeliveryRecord delivery, DeliveryTarget target) {
        URI uri;
        try {
            uri = policy.requireAllowed(target.url());
        } catch (OutboundPolicy.BlockedException e) {
            return SendOutcome.blocked(e.getMessage());
        }

        String timestamp = Instant.now().toString();
        // The signature covers exactly the bytes that are sent, so the choice of body has to be made
        // before signing, not after.
        String body = target.sendsRawPayload() ? delivery.payloadJson() : body(delivery);
        String signature = Hashes.hmacSha256Hex(Hashes.utf8(target.signingSecret()),
                Hashes.utf8(timestamp + "." + body));

        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofMillis(target.timeoutMs()))
                .header("Content-Type", "application/json")
                .header("User-Agent", "EventFlow/0.1")
                .header("X-EventFlow-Event-Id", delivery.eventId().toString())
                .header("X-EventFlow-Delivery-Id", delivery.id().toString())
                .header("X-EventFlow-Attempt", String.valueOf(delivery.attempts() + 1))
                .header("X-EventFlow-Timestamp", timestamp)
                .header("X-EventFlow-Signature", "sha256=" + signature);
        if (target.hasAuthHeader()) {
            // Whatever the receiver asked for: Authorization, X-Api-Key, anything. The name was
            // validated at configuration time, so it cannot overwrite the signature headers above.
            builder.header(target.authHeaderName(), target.authHeaderValue());
        }
        HttpRequest request = builder
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();

        try {
            HttpResponse<InputStream> response =
                    client.send(request, HttpResponse.BodyHandlers.ofInputStream());
            // The body is drained (bounded) and closed even though it is not used: leaving it open
            // keeps the connection alive and would leak one handle per delivery.
            drain(response.body());
            int status = response.statusCode();
            if (status >= 200 && status < 300) {
                return SendOutcome.success(status);
            }
            if (status == 408 || status == 425 || status == 429 || status >= 500) {
                return SendOutcome.retryable(status, "HTTP_" + status,
                        "receiver answered " + status, retryAfter(response));
            }
            return SendOutcome.permanent(status, "receiver answered " + status);
        } catch (HttpTimeoutException e) {
            return SendOutcome.retryable(null, "TIMEOUT",
                    "no response within " + target.timeoutMs() + " ms", null);
        } catch (IOException e) {
            return SendOutcome.retryable(null, "CONNECTION", describe(e), null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return SendOutcome.retryable(null, "INTERRUPTED", "worker was interrupted", null);
        }
    }

    /**
     * What went wrong, in a form that can be read from a database row.
     *
     * <p>A bare {@code e.getMessage()} is not enough: the JDK's own HTTP client wraps the real
     * failure in a {@code ConnectException} whose message is null, and the reason - an unresolvable
     * host, a refused connection, a closed channel - sits in the cause chain. Recording only the
     * outer message produced rows that all read {@code ConnectException: null}, which says nothing
     * about the cause and cannot be told apart from any other connection failure. The chain is
     * walked here, so the row names the failure that can actually be acted on.</p>
     */
    static String describe(IOException e) {
        StringBuilder text = new StringBuilder(e.getClass().getSimpleName());
        Throwable cause = e.getCause();
        int depth = 0;
        while (cause != null && depth < 5) {
            String message = cause.getMessage();
            text.append(" <- ").append(cause.getClass().getSimpleName());
            if (message != null && !message.isBlank()) {
                text.append(": ").append(message);
            }
            cause = cause.getCause();
            depth++;
        }
        if (cause != null) {
            text.append(" <- (deeper cause omitted)");
        }
        return text.toString();
    }

    /** The body the receiver sees. {@code payload} is embedded as a document, not as a string. */
    static String body(DeliveryRecord delivery) {
        StringBuilder json = new StringBuilder(512);
        json.append('{')
                .append("\"deliveryId\":").append(Json.quote(delivery.id().toString())).append(',')
                .append("\"eventId\":").append(Json.quote(delivery.eventId().toString())).append(',')
                .append("\"eventType\":").append(Json.quote(delivery.eventType())).append(',')
                .append("\"attempt\":").append(delivery.attempts() + 1).append(',')
                .append("\"round\":").append(delivery.attemptRound()).append(',')
                .append("\"sentAt\":").append(Json.quote(Instant.now().toString())).append(',')
                .append("\"payload\":").append(delivery.payloadJson() == null ? "null" : delivery.payloadJson())
                .append('}');
        return json.toString();
    }

    private void drain(InputStream stream) {
        if (stream == null) {
            return;
        }
        try (stream) {
            byte[] buffer = new byte[4096];
            int total = 0;
            int read;
            while (total < config.maxResponseBytes() && (read = stream.read(buffer)) != -1) {
                total += read;
            }
        } catch (IOException e) {
            log.debug("ignoring error while draining response body: {}", e.getMessage());
        }
    }

    /** Accepts both forms the RFC allows: delta seconds and an HTTP date. */
    static Duration retryAfter(HttpResponse<?> response) {
        String raw = response.headers().firstValue("Retry-After").orElse(null);
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Duration.ofSeconds(Long.parseLong(raw.trim()));
        } catch (NumberFormatException ignored) {
            // fall through to the date form
        }
        try {
            ZonedDateTime when = ZonedDateTime.parse(raw.trim(), DateTimeFormatter.RFC_1123_DATE_TIME);
            Duration delta = Duration.between(Instant.now(), when.toInstant());
            return delta.isNegative() ? Duration.ZERO : delta;
        } catch (DateTimeParseException e) {
            log.debug("ignoring unparseable Retry-After header: {}", raw);
            return null;
        }
    }
}
