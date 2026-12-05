package com.eventflow.outbox;

import com.eventflow.common.Json;
import com.eventflow.event.NewAcceptedEvent;
import java.util.UUID;

/**
 * The message EventFlow publishes: an envelope around the raw payload.
 *
 * <p>The envelope carries the identity of the event (ids, digest, timestamps) so a downstream
 * consumer never has to guess which event a payload belongs to, and can dedupe on {@code eventId}
 * when the relay publishes a record twice.</p>
 */
public final class OutboxEnvelope {

    private OutboxEnvelope() {
    }

    public static String json(UUID outboxId, NewAcceptedEvent event, String sourceKey, String topic) {
        StringBuilder json = new StringBuilder(512);
        json.append('{')
                .append("\"outboxId\":").append(Json.quote(outboxId.toString())).append(',')
                .append("\"eventId\":").append(Json.quote(event.id().toString())).append(',')
                .append("\"workspaceId\":").append(Json.quote(event.workspaceId().toString())).append(',')
                .append("\"sourceId\":").append(Json.quote(event.sourceId().toString())).append(',')
                .append("\"sourceKey\":").append(Json.quote(sourceKey)).append(',')
                .append("\"topic\":").append(Json.quote(topic)).append(',')
                .append("\"eventType\":").append(Json.quote(event.eventType())).append(',')
                .append("\"eventVersion\":").append(Json.quote(event.eventVersion())).append(',')
                .append("\"occurredAt\":").append(event.occurredAt() == null
                        ? "null" : Json.quote(event.occurredAt().toString())).append(',')
                .append("\"receivedAt\":").append(Json.quote(event.receivedAt().toString())).append(',')
                .append("\"correlationId\":").append(Json.quote(event.correlationId())).append(',')
                .append("\"payloadDigest\":").append(Json.quote(event.payloadDigest())).append(',')
                .append("\"payloadBytes\":").append(event.payloadBytes()).append(',')
                // The payload is already validated as JSON by the jsonb cast before this is stored,
                // so it is embedded as a document rather than as an escaped string.
                .append("\"payload\":").append(event.rawPayload())
                .append('}');
        return json.toString();
    }
}
