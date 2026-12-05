package com.eventflow.routing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * Consumes accepted events and routes them.
 *
 * <p>The listener returns only after {@link RoutingService#route} committed, and the container
 * commits the offset after the listener returns: the offset therefore never runs ahead of the
 * decisions and deliveries. A redelivery of the same record is harmless because routing_run makes
 * the second pass a no-op.</p>
 *
 * <p>Ordering scope: the outbox relay publishes with the event id as the partition key, so a single
 * event's messages are ordered, but events are not ordered relative to each other. Delivery order to
 * a target is explicitly not guaranteed — per-target concurrency and retries both reorder.</p>
 */
@Component
public class RouteConsumer {

    private static final Logger log = LoggerFactory.getLogger(RouteConsumer.class);

    private final RoutingService routing;
    /** Jackson 2, owned: see {@link RuleMatcher}. */
    private final ObjectMapper mapper = new ObjectMapper();

    public RouteConsumer(RoutingService routing) {
        this.routing = routing;
    }

    @KafkaListener(
            topics = "${eventflow.topic}",
            groupId = "eventflow-routing",
            concurrency = "${eventflow.routing.concurrency:2}",
            autoStartup = "${eventflow.routing.consumer-enabled:true}")
    public void onEvent(ConsumerRecord<String, String> record) throws Exception {
        JsonNode envelope = mapper.readTree(record.value());
        UUID eventId = UUID.fromString(text(envelope, "eventId"));
        RoutingService.RoutingOutcome outcome = routing.route(
                eventId,
                UUID.fromString(text(envelope, "workspaceId")),
                UUID.fromString(text(envelope, "sourceId")),
                text(envelope, "eventType"),
                envelope.path("payload"));
        if (outcome.alreadyRouted()) {
            log.debug("event {} was already routed, offset {} ignored", eventId, record.offset());
        } else if (outcome.rulesMatched() == 0) {
            log.info("event {} matched no rule ({} evaluated)", eventId, outcome.rulesEvaluated());
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            throw new IllegalArgumentException("envelope is missing " + field);
        }
        return value.asText();
    }
}
