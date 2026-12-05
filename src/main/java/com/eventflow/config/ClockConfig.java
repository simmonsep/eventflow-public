package com.eventflow.config;

import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * A single clock for the application. Signature tolerance, received-at timestamps and retry
 * scheduling all read the same source, which is what makes the time-window tests deterministic.
 */
@Configuration
public class ClockConfig {

    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }
}
