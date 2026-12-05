package com.eventflow.ingress;

import com.eventflow.common.Hashes;
import com.eventflow.config.EventFlowProperties;
import com.eventflow.event.AcceptedEventRepository;
import com.eventflow.event.NewAcceptedEvent;
import com.eventflow.observability.IngestMetrics;
import com.eventflow.outbox.OutboxEnvelope;
import com.eventflow.outbox.OutboxRepository;
import com.eventflow.source.EventSource;
import com.eventflow.source.EventSourceRepository;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Accepts an authenticated webhook and commits the event together with its outbox record.
 *
 * <p>Order of checks is deliberate and follows the design note: authenticate the source, bound the
 * payload, verify the signature over the raw bytes, and only then parse and store. Nothing is
 * written before the signature is known to be good, so a forged request cannot leave a row behind.</p>
 *
 * <p>The commit is the promise. A {@code 2xx} is only returned once the transaction that wrote both
 * the event and the outbox row has committed, which is what lets the caller stop retrying.</p>
 */
@Service
public class IngestService {

    private static final Logger log = LoggerFactory.getLogger(IngestService.class);
    private static final int MAX_IDEMPOTENCY_KEY = 200;
    private static final int MAX_EVENT_TYPE = 120;
    private static final int MAX_EVENT_VERSION = 40;

    private final EventSourceRepository sources;
    private final AcceptedEventRepository events;
    private final OutboxRepository outbox;
    private final IngressRejectionRepository rejections;
    private final SignatureVerifiers verifiers;
    private final TransactionTemplate transactions;
    private final EventFlowProperties properties;
    private final IngestMetrics metrics;
    private final Clock clock;

    public IngestService(EventSourceRepository sources,
                         AcceptedEventRepository events,
                         OutboxRepository outbox,
                         IngressRejectionRepository rejections,
                         SignatureVerifiers verifiers,
                         TransactionTemplate transactions,
                         EventFlowProperties properties,
                         IngestMetrics metrics,
                         Clock clock) {
        this.sources = sources;
        this.events = events;
        this.outbox = outbox;
        this.rejections = rejections;
        this.verifiers = verifiers;
        this.transactions = transactions;
        this.properties = properties;
        this.metrics = metrics;
        this.clock = clock;
    }

    public IngestResult accept(String sourceKey, byte[] body, HttpHeaders headers) {
        long startedAt = System.nanoTime();
        try {
            return doAccept(sourceKey, body, headers);
        } finally {
            metrics.recordIngestDuration(Duration.ofNanos(System.nanoTime() - startedAt));
        }
    }

    private IngestResult doAccept(String sourceKey, byte[] body, HttpHeaders headers) {
        EventSource source = sources.findByKey(sourceKey)
                .orElseThrow(() -> reject(HttpStatus.NOT_FOUND, "unknown_source",
                        "No source is configured for key '" + sourceKey + "'"));

        if (!source.enabled()) {
            throw reject(HttpStatus.FORBIDDEN, "source_disabled", "Source is disabled");
        }
        if (body == null || body.length == 0) {
            throw reject(HttpStatus.BAD_REQUEST, "empty_payload", "Request body is empty");
        }
        if (body.length > source.maxPayloadBytes()) {
            throw reject(HttpStatus.PAYLOAD_TOO_LARGE, "payload_too_large",
                    "Payload is " + body.length + " bytes, limit is " + source.maxPayloadBytes());
        }

        WebhookSignatureVerifier verifier = verifiers.forAdapter(source.adapter());
        verifier.verify(source, body, headers, clock.instant());

        String idempotencyKey = trim(verifier.idempotencyKey(source, headers), MAX_IDEMPOTENCY_KEY);
        String eventType = trim(verifier.eventType(source, headers), MAX_EVENT_TYPE);
        String eventVersion = trim(verifier.eventVersion(headers), MAX_EVENT_VERSION);
        Instant occurredAt = verifier.occurredAt(headers).orElse(null);
        String correlationId = verifier.correlationId(headers).orElse(null);

        String rawPayload = new String(body, StandardCharsets.UTF_8);
        String digest = Hashes.sha256Hex(body);
        Instant receivedAt = clock.instant();

        guardBacklog();

        for (int attempt = 0; attempt < 2; attempt++) {
            UUID eventId = UUID.randomUUID();
            UUID outboxId = UUID.randomUUID();
            NewAcceptedEvent event = new NewAcceptedEvent(eventId, source.workspaceId(), source.id(),
                    idempotencyKey, digest, eventType, eventVersion, occurredAt, receivedAt,
                    correlationId, rawPayload, body.length);
            String envelope = OutboxEnvelope.json(outboxId, event, source.key(), properties.topic());

            try {
                transactions.executeWithoutResult(status -> {
                    events.insert(event);
                    outbox.insert(outboxId, eventId, properties.topic(), envelope);
                });
                metrics.ingressAccepted();
                log.info("Accepted event {} from {} (key {}, type {}, {} bytes)",
                        eventId, source.key(), idempotencyKey, eventType, body.length);
                return IngestResult.accepted(eventId, receivedAt);
            } catch (DuplicateKeyException duplicate) {
                Optional<AcceptedEventRepository.ExistingEvent> existing =
                        events.findExisting(source.workspaceId(), source.id(), idempotencyKey);
                if (existing.isEmpty()) {
                    // The row was removed between our insert and our read (retention ran). Retrying
                    // once is correct: the idempotency key is free again.
                    continue;
                }
                return resolveDuplicate(source, existing.get(), idempotencyKey, digest, receivedAt);
            } catch (DataIntegrityViolationException invalid) {
                if (isInvalidJson(invalid)) {
                    throw reject(HttpStatus.BAD_REQUEST, "invalid_payload",
                            "Payload is not a valid JSON document");
                }
                throw invalid;
            }
        }
        throw reject(HttpStatus.CONFLICT, "idempotency_race",
                "The idempotency key is being raced by concurrent requests; retry the delivery");
    }

    private IngestResult resolveDuplicate(EventSource source,
                                          AcceptedEventRepository.ExistingEvent existing,
                                          String idempotencyKey,
                                          String digest,
                                          Instant receivedAt) {
        if (existing.payloadDigest().equals(digest)) {
            metrics.ingressDuplicate();
            log.info("Duplicate delivery for {} key {}: returning original event {}",
                    source.key(), idempotencyKey, existing.id());
            return IngestResult.duplicate(existing.id(), existing.receivedAt());
        }

        rejections.recordDigestConflict(source.workspaceId(), source.id(), idempotencyKey,
                digest, existing.id(), receivedAt);
        metrics.ingressConflict();
        log.warn("Idempotency conflict for {} key {}: stored digest {} differs from offered {}",
                source.key(), idempotencyKey, existing.payloadDigest(), digest);
        // Not 2xx on purpose: the caller must not treat this delivery as accepted.
        throw reject(HttpStatus.CONFLICT, "idempotency_digest_mismatch",
                "Idempotency key was already used with a different payload (event "
                        + existing.id() + ")");
    }

    /**
     * Refuses new work while the outbox is too far behind. Accepting would only move the backlog
     * into the request path, so the limit is enforced before anything is written; already accepted
     * events keep their rows.
     */
    private void guardBacklog() {
        int limit = properties.ingress() == null ? 0 : properties.ingress().maxPendingOutbox();
        if (limit <= 0) {
            return;
        }
        long pending = outbox.countPending();
        if (pending >= limit) {
            // Through `reject`, so this refusal is counted like every other one. It was the only
            // one that bypassed the counter, which left the most operationally interesting refusal
            // - the one an operator would page on - as the only one a scraper could not see.
            throw reject(HttpStatus.SERVICE_UNAVAILABLE, "outbox_backlog",
                    "Outbox has " + pending + " pending records, limit is " + limit,
                    Duration.ofSeconds(5));
        }
    }

    private IngestRejectedException reject(HttpStatus status, String code, String message) {
        return reject(status, code, message, null);
    }

    private IngestRejectedException reject(HttpStatus status, String code, String message,
                                           Duration retryAfter) {
        metrics.ingressRejected(code);
        return new IngestRejectedException(status, code, message, retryAfter);
    }

    private static String trim(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    /** 22P02 is PostgreSQL's "invalid text representation", i.e. the body is not JSON. */
    private static boolean isInvalidJson(Throwable failure) {
        Throwable cause = failure;
        while (cause != null) {
            if (cause instanceof SQLException sql && "22P02".equals(sql.getSQLState())) {
                return true;
            }
            cause = cause.getCause();
        }
        return false;
    }
}
