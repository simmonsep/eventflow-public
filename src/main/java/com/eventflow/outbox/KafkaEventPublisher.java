package com.eventflow.outbox;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

/**
 * Publishes through the shared {@link KafkaTemplate} and blocks until the broker acknowledges.
 *
 * <p>The partition key is the aggregate id, so all records of one event land on one partition and a
 * redelivery cannot overtake itself. Headers carry the ids a consumer needs for de-duplication
 * without parsing the envelope.</p>
 */
@Component
public class KafkaEventPublisher implements EventPublisher {

    private static final Logger log = LoggerFactory.getLogger(KafkaEventPublisher.class);

    private final KafkaTemplate<String, String> kafkaTemplate;

    public KafkaEventPublisher(KafkaTemplate<String, String> kafkaTemplate) {
        this.kafkaTemplate = kafkaTemplate;
    }

    @Override
    public void publish(OutboxRecord record, Duration timeout) throws Exception {
        ProducerRecord<String, String> message = new ProducerRecord<>(
                record.topic(), null, record.partitionKey(), record.payload());
        message.headers().add(new RecordHeader("eventflow-outbox-id", bytes(record.id().toString())));
        message.headers().add(new RecordHeader("eventflow-event-id", bytes(record.aggregateId().toString())));
        message.headers().add(new RecordHeader("eventflow-attempt", bytes(String.valueOf(record.attempts() + 1))));

        kafkaTemplate.send(message).get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        log.debug("Published outbox {} (event {}) to {}", record.id(), record.aggregateId(), record.topic());
    }

    private static byte[] bytes(String value) {
        return value.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }
}
