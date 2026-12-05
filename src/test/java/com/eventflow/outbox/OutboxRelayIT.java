package com.eventflow.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.eventflow.common.Hashes;
import com.eventflow.config.EventFlowProperties;
import com.eventflow.ingress.IngestService;
import com.eventflow.ingress.IngressHeaders;
import com.eventflow.observability.IngestMetrics;
import com.eventflow.source.EventSource;
import com.eventflow.source.EventSourceRepository;
import com.eventflow.source.SourceAdapter;
import com.eventflow.support.IntegrationSupport;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;

/**
 * The outbox path against a real broker: committed record in, acknowledged message out, published
 * only after the broker said yes.
 */
@SpringBootTest
class OutboxRelayIT extends IntegrationSupport {

    private static final String SECRET = "it-secret";
    private static final String SOURCE_KEY = "it-generic";

    @Autowired
    private OutboxRelay relay;
    @Autowired
    private OutboxRepository outbox;
    @Autowired
    private EventSourceRepository sources;
    @Autowired
    private IngestService ingest;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private EventFlowProperties properties;
    @Autowired
    private IngestMetrics metrics;
    @Autowired
    private Clock clock;
    @Autowired
    private KafkaTemplate<String, String> kafkaTemplate;

    @Value("${spring.kafka.bootstrap-servers}")
    private String bootstrapServers;
    @Value("${eventflow.topic}")
    private String topic;

    @BeforeEach
    void reset() {
        truncate(jdbc);
        UUID workspaceId = UUID.randomUUID();
        sources.insertWorkspace(workspaceId, "it", "Integration test workspace");
        sources.insert(new EventSource(UUID.randomUUID(), workspaceId, SOURCE_KEY, "IT source",
                SourceAdapter.GENERIC, SECRET, 300, 168, 1048576, true));
    }

    private UUID acceptOne(String key) {
        byte[] body = ("{\"action\":\"completed\",\"key\":\"" + key + "\"}").getBytes(StandardCharsets.UTF_8);
        String timestamp = String.valueOf(Instant.now().getEpochSecond());
        byte[] head = (timestamp + ".").getBytes(StandardCharsets.UTF_8);
        byte[] joined = new byte[head.length + body.length];
        System.arraycopy(head, 0, joined, 0, head.length);
        System.arraycopy(body, 0, joined, head.length, body.length);

        HttpHeaders headers = new HttpHeaders();
        headers.add(IngressHeaders.SIGNATURE,
                "t=" + timestamp + ",v1=" + Hashes.hmacSha256Hex(Hashes.utf8(SECRET), joined));
        headers.add(IngressHeaders.IDEMPOTENCY_KEY, key);
        headers.add(IngressHeaders.EVENT_TYPE, "ci.completed");
        return ingest.accept(SOURCE_KEY, body, headers).eventId();
    }

    private List<ConsumerRecord<String, String>> awaitMessages(String expectedKey, Duration timeout) {
        Properties config = new Properties();
        config.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        config.put(ConsumerConfig.GROUP_ID_CONFIG, "it-" + UUID.randomUUID());
        config.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        config.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        config.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        config.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");

        List<ConsumerRecord<String, String>> matched = new ArrayList<>();
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(config)) {
            consumer.subscribe(List.of(topic));
            long deadline = System.currentTimeMillis() + timeout.toMillis();
            while (System.currentTimeMillis() < deadline) {
                ConsumerRecords<String, String> records = consumer.poll(Duration.ofMillis(400));
                for (ConsumerRecord<String, String> record : records) {
                    if (expectedKey.equals(record.key())) {
                        matched.add(record);
                    }
                }
                if (!matched.isEmpty()) {
                    break;
                }
            }
        }
        return matched;
    }

    @Test
    @DisplayName("a committed record is published, acknowledged, then marked published")
    void publishesAndMarksPublished() {
        UUID eventId = acceptOne("relay-1");
        UUID outboxId = jdbc.queryForObject("select id from outbox_record", UUID.class);

        OutboxRelay.RelayOutcome outcome = relay.relayOnce();

        assertThat(outcome.claimed()).isEqualTo(1);
        assertThat(outcome.published()).isEqualTo(1);
        assertThat(outbox.findStatus(outboxId)).contains("PUBLISHED");
        // Typed local: assertThat(Timestamp) is ambiguous against the IntPredicate/Predicate
        // overloads, so let the compiler bind the row mapper first.
        java.sql.Timestamp publishedAt = jdbc.queryForObject(
                "select published_at from outbox_record", (rs, rowNum) -> rs.getTimestamp(1));
        assertThat(publishedAt).isNotNull();

        List<ConsumerRecord<String, String>> messages = awaitMessages(eventId.toString(), Duration.ofSeconds(20));
        assertThat(messages).hasSize(1);
        ConsumerRecord<String, String> message = messages.get(0);
        assertThat(message.value()).contains(eventId.toString());
        // Assert on the field, not on the exact bytes: the writer pretty-prints, so a substring
        // match on `"eventType":"x"` would fail for a reason that has nothing to do with the relay.
        assertThat(com.jayway.jsonpath.JsonPath.<String>read(message.value(), "$.eventType"))
                .isEqualTo("ci.completed");
        // The partition key is the event id, so a redelivery cannot overtake itself.
        assertThat(message.key()).isEqualTo(eventId.toString());
        assertThat(new String(message.headers().lastHeader("eventflow-outbox-id").value(), StandardCharsets.UTF_8))
                .isEqualTo(outboxId.toString());

        // Nothing left to claim: a second cycle is a no-op, which is what stops double publishing.
        assertThat(relay.relayOnce().claimed()).isZero();
    }

    @Test
    @DisplayName("a relay that lost its lease cannot mark the record published")
    void staleLeaseCannotMarkPublished() {
        acceptOne("relay-2");
        UUID outboxId = jdbc.queryForObject("select id from outbox_record", UUID.class);

        List<OutboxRecord> first = outbox.claim(10, "owner-a", Duration.ofSeconds(30));
        assertThat(first).hasSize(1);
        int firstVersion = first.get(0).leaseVersion();

        // Simulate the owner dying mid-publish: the lease expires and another relay takes over.
        jdbc.update("update outbox_record set lease_expires_at = now() - interval '1 second' where id = ?", outboxId);
        List<OutboxRecord> second = outbox.claim(10, "owner-b", Duration.ofSeconds(30));
        assertThat(second).hasSize(1);
        assertThat(second.get(0).leaseVersion()).isEqualTo(firstVersion + 1);

        assertThat(outbox.markPublished(outboxId, firstVersion)).isFalse();
        assertThat(outbox.markPublished(outboxId, second.get(0).leaseVersion())).isTrue();
        assertThat(outbox.findStatus(outboxId)).contains("PUBLISHED");
    }

    @Test
    @DisplayName("a publish failure keeps the record PENDING with a retry time and the error")
    void publishFailureDefers() {
        acceptOne("relay-3");
        UUID outboxId = jdbc.queryForObject("select id from outbox_record", UUID.class);

        OutboxRelay broken = new OutboxRelay(outbox,
                (record, timeout) -> {
                    throw new IllegalStateException("broker down");
                },
                properties, metrics, clock);

        OutboxRelay.RelayOutcome outcome = broken.relayOnce();

        assertThat(outcome.deferred()).isEqualTo(1);
        assertThat(outcome.published()).isZero();
        assertThat(outbox.findStatus(outboxId)).contains("PENDING");
        assertThat(jdbc.queryForObject("select attempts from outbox_record where id = ?", Integer.class, outboxId))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject("select last_error from outbox_record where id = ?", String.class, outboxId))
                .contains("broker down");
        assertThat(jdbc.queryForObject("select next_attempt_at > now() from outbox_record where id = ?",
                Boolean.class, outboxId)).isTrue();

        // And the record is still deliverable: the real relay picks it up once the retry time passes.
        jdbc.update("update outbox_record set next_attempt_at = now() - interval '1 second' where id = ?", outboxId);
        assertThat(relay.relayOnce().published()).isEqualTo(1);
        assertThat(outbox.findStatus(outboxId)).contains("PUBLISHED");
    }

    @Test
    @DisplayName("published-but-not-marked republishes, which is the documented at-least-once window")
    void publishWithoutMarkRepublishes() throws Exception {
        UUID eventId = acceptOne("relay-4");
        UUID outboxId = jdbc.queryForObject("select id from outbox_record", UUID.class);

        List<OutboxRecord> claimed = outbox.claim(10, "owner-a", Duration.ofSeconds(30));
        OutboxRecord record = claimed.get(0);
        // The broker accepted it, then the process died before the status update.
        new KafkaEventPublisher(kafkaTemplate).publish(record, Duration.ofSeconds(10));
        jdbc.update("update outbox_record set lease_expires_at = now() - interval '1 second' where id = ?", outboxId);

        OutboxRelay.RelayOutcome outcome = relay.relayOnce();
        assertThat(outcome.published()).isEqualTo(1);

        List<ConsumerRecord<String, String>> messages = awaitMessages(eventId.toString(), Duration.ofSeconds(20));
        assertThat(messages).isNotEmpty();
        // Same key on every copy: the consumer dedupes on it, which is why the key is the event id.
        assertThat(messages).allMatch(m -> eventId.toString().equals(m.key()));
    }
}
