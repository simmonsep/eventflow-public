package com.eventflow.support;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Infrastructure plus a deliberately still pipeline.
 *
 * <p>Tests that assert on exact delivery states drive the relay, the consumer and the worker by hand
 * ({@code relayOnce()}, {@code routeOnce()}, {@code pollOnce()}). A background loop would race the
 * assertions and, worse, consume the very message a test is about to publish.</p>
 *
 * <p>{@link WorkbenchE2EIT} is the exception: it needs the real pipeline and extends
 * {@link ContainerSupport} directly.</p>
 */
public abstract class IntegrationSupport extends ContainerSupport {

    @DynamicPropertySource
    static void stillPipeline(DynamicPropertyRegistry registry) {
        registry.add("eventflow.outbox.relay-enabled", () -> "false");
        registry.add("eventflow.routing.consumer-enabled", () -> "false");
        registry.add("eventflow.delivery.worker-enabled", () -> "false");
    }
}
