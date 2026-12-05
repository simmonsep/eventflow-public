package com.eventflow.config;

import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.TopicPartition;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;

/**
 * How a routing failure is handled.
 *
 * <p>Two classes of failure are separated on purpose. A transient one (database blip, broker
 * hiccup) is retried a few times and then parked in the dead letter topic with its offset
 * committed, so one bad record cannot block the partition forever. A record that cannot even be
 * parsed is not retried at all: retrying a malformed envelope three times only delays the
 * inevitable and doubles the noise.</p>
 */
@Configuration
public class KafkaConsumerConfig {

    public static final String DLT_SUFFIX = ".DLT";

    @Bean
    public DefaultErrorHandler kafkaErrorHandler(KafkaTemplate<String, String> template) {
        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(template,
                (record, ex) -> new TopicPartition(record.topic() + DLT_SUFFIX, record.partition()));
        DefaultErrorHandler handler = new DefaultErrorHandler(recoverer, new FixedBackOff(500L, 3L));
        handler.addNotRetryableExceptions(IllegalArgumentException.class);
        return handler;
    }

    @Bean
    public NewTopic deadLetterTopic(EventFlowProperties properties) {
        return TopicBuilder.name(properties.topic() + DLT_SUFFIX)
                .partitions(1)
                .replicas(1)
                .build();
    }
}
