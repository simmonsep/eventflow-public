package com.eventflow;

import com.eventflow.config.EventFlowProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * EventFlow: reliable event intake, delivery and replayable diagnostics.
 *
 * <p>Phase A ships one vertical slice: an authenticated webhook is accepted, the event and its
 * outbox record are committed in the same transaction, and a relay publishes that record to Kafka
 * only after the broker acknowledged it.</p>
 */
@SpringBootApplication
@EnableConfigurationProperties(EventFlowProperties.class)
@EnableScheduling
public class EventFlowApplication {

    public static void main(String[] args) {
        SpringApplication.run(EventFlowApplication.class, args);
    }
}
