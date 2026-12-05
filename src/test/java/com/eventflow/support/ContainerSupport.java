package com.eventflow.support;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Real PostgreSQL and Kafka for the integration tests, and nothing else.
 *
 * <p>Two modes, one code path:</p>
 * <ul>
 *   <li>no environment set → Testcontainers starts both (the CI and laptop default);</li>
 *   <li>{@code EVENTFLOW_IT_PG_URL} / {@code EVENTFLOW_IT_KAFKA} set → those instances are used. The
 *       dev server runs the compose stack, and mounting the host Docker socket into a build container
 *       just to start a second broker is worse than pointing the tests at the running one.</li>
 * </ul>
 *
 * <p>This class deliberately says nothing about whether the relay, the consumer and the worker run.
 * Tests that drive those by hand extend {@link IntegrationSupport}; the end-to-end test that needs
 * them live extends this class and turns them on. Keeping the two apart is what makes the
 * difference explicit rather than a property that silently wins over another.</p>
 */
public abstract class ContainerSupport {

    private static final String PG_URL = read("EVENTFLOW_IT_PG_URL");
    // Testcontainers 2.x moved the PostgreSQL module to org.testcontainers.postgresql and dropped
    // the self-referential generic (PostgreSQLContainer<SELF>); the 1.x style does not compile.
    private static PostgreSQLContainer postgres;
    private static KafkaContainer kafka;

    static {
        if (PG_URL == null) {
            postgres = new PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine"))
                    .withDatabaseName("eventflow_it")
                    .withUsername("eventflow")
                    .withPassword("eventflow");
            kafka = new KafkaContainer(DockerImageName.parse("apache/kafka:4.0.0"));
            postgres.start();
            kafka.start();
        }
    }

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        if (postgres != null) {
            registry.add("spring.datasource.url", postgres::getJdbcUrl);
            registry.add("spring.datasource.username", postgres::getUsername);
            registry.add("spring.datasource.password", postgres::getPassword);
            registry.add("spring.kafka.bootstrap-servers", kafka::getBootstrapServers);
        } else {
            registry.add("spring.datasource.url", () -> PG_URL);
            registry.add("spring.datasource.username", () -> readOrDefault("EVENTFLOW_IT_PG_USER", "eventflow"));
            registry.add("spring.datasource.password", () -> readOrDefault("EVENTFLOW_IT_PG_PASSWORD", "eventflow"));
            registry.add("spring.kafka.bootstrap-servers", () -> readOrDefault("EVENTFLOW_IT_KAFKA", "kafka:9092"));
        }
        registry.add("eventflow.demo.seed", () -> "false");
        // The delivery tests call a receiver on loopback. That is only reachable because the exact
        // host is allowlisted here; the production default (HTTPS, public addresses only) is not
        // weakened by this — it is a test-scoped configuration.
        registry.add("eventflow.outbound.allow-insecure-http", () -> "true");
        registry.add("eventflow.outbound.host-allowlist", () -> "127.0.0.1,localhost");
        registry.add("eventflow.delivery.max-total-lifetime", () -> "10m");
        // Deterministic accounts. The plain password form is hashed in memory at startup; tests
        // never depend on a generated password printed to a log.
        registry.add("eventflow.security.jwt-secret", () -> "integration-test-jwt-secret");
        registry.add("eventflow.security.users[0].username", () -> "admin");
        registry.add("eventflow.security.users[0].password", () -> "test-admin");
        registry.add("eventflow.security.users[0].role", () -> "ADMIN");
        registry.add("eventflow.security.users[0].workspace", () -> "demo");
        registry.add("eventflow.security.users[1].username", () -> "viewer");
        registry.add("eventflow.security.users[1].password", () -> "test-viewer");
        registry.add("eventflow.security.users[1].role", () -> "VIEWER");
        registry.add("eventflow.security.users[1].workspace", () -> "demo");
    }

    protected static void truncate(JdbcTemplate jdbc) {
        // Ordered newest-first for readability; `cascade` is what actually resolves the foreign
        // keys, including the delivery tables added in Phase B and the diagnosis tables in Phase D.
        jdbc.execute("""
                truncate table diagnosis_evidence, diagnosis_finding, diagnosis_tool_call,
                               diagnosis_run,
                               delivery_attempt, delivery, replay_batch, route_decision, routing_run,
                               routing_rule, delivery_target,
                               ingress_rejection, outbox_record, accepted_event, event_source, workspace
                cascade
                """);
    }

    static String read(String name) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? null : value;
    }

    static String readOrDefault(String name, String fallback) {
        String value = read(name);
        return value == null ? fallback : value;
    }
}
