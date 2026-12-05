package com.eventflow.config;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

/**
 * Topics are declared, not created on first write. A wrong topic name then fails loudly at
 * startup instead of quietly producing into a topic nobody consumes.
 */
@Configuration
public class KafkaTopicConfig {

    @Bean
    public NewTopic eventTopic(EventFlowProperties properties) {
        return TopicBuilder.name(properties.topic())
                .partitions(3)
                .replicas(1)
                .build();
    }
}
