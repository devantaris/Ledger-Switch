package com.ledgerswitch.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.fasterxml.jackson.databind.JsonNode;
import com.ledgerswitch.payments.MerchantRepository;
import com.ledgerswitch.support.AbstractIntegrationTest;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.kafka.KafkaContainer;

/** End to end: payment -> outbox row -> relay -> Kafka -> merchant webhook + analytics consumer. */
class OutboxKafkaTest extends AbstractIntegrationTest {

    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:3.9.1");
    static HttpServer merchantEndpoint;
    static final List<String> received = new CopyOnWriteArrayList<>();

    @BeforeAll
    static void startMerchantEndpoint() throws Exception {
        merchantEndpoint = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        merchantEndpoint.createContext("/hooks", ex -> {
            received.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            ex.sendResponseHeaders(204, -1);
            ex.close();
        });
        merchantEndpoint.start();
    }

    @AfterAll
    static void stopMerchantEndpoint() {
        merchantEndpoint.stop(0);
    }

    @DynamicPropertySource
    static void kafka(DynamicPropertyRegistry registry) {
        KAFKA.start();
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        registry.add("spring.kafka.listener.auto-startup", () -> "true");
        registry.add("ledgerswitch.outbox.relay.enabled", () -> "true");
        registry.add("ledgerswitch.outbox.relay.interval", () -> "100ms");
    }

    @Autowired
    MerchantRepository merchants;
    @Autowired
    JdbcClient jdbc;

    @Test
    void captured_payment_events_reach_kafka_and_the_merchant() throws Exception {
        UUID merchant = UUID.randomUUID();
        merchants.insert(merchant, "Webhook Merchant", 150,
                "http://127.0.0.1:" + merchantEndpoint.getAddress().getPort() + "/hooks");

        Response p = postAs(merchant, Map.of("amount", 25_000, "currency", "INR"));
        assertThat(p.text("status")).isEqualTo("CAPTURED");

        // 1. Raw Kafka: created, authorized, captured for this payment, in order (same key -> same partition).
        List<String> types = new CopyOnWriteArrayList<>();
        Properties cfg = new Properties();
        cfg.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
        cfg.put(ConsumerConfig.GROUP_ID_CONFIG, "test-" + UUID.randomUUID());
        cfg.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        try (KafkaConsumer<String, String> consumer =
                     new KafkaConsumer<>(cfg, new StringDeserializer(), new StringDeserializer())) {
            consumer.subscribe(List.of("payment-events"));
            await().atMost(Duration.ofSeconds(30)).until(() -> {
                consumer.poll(Duration.ofMillis(500)).forEach(rec -> {
                    if (rec.key().equals(p.text("id"))) {
                        try {
                            types.add(json.readTree(rec.value()).get("event_type").asText());
                        } catch (Exception e) {
                            throw new IllegalStateException(e);
                        }
                    }
                });
                return types.contains("payment.captured");
            });
        }
        assertThat(types).containsSubsequence("payment.created", "payment.authorized", "payment.captured");

        // 2. Merchant webhook delivered (at least once) for the capture.
        await().atMost(Duration.ofSeconds(30)).until(() -> received.stream().anyMatch(b -> b.contains("payment.captured")
                && b.contains(p.text("id"))));

        // 3. Outbox drained; analytics consumer recorded each event exactly once.
        await().atMost(Duration.ofSeconds(30)).until(() ->
                jdbc.sql("SELECT count(*) FROM outbox WHERE aggregate_id = :id AND published_at IS NULL")
                        .param("id", p.id()).query(Long.class).single() == 0);
        await().atMost(Duration.ofSeconds(30)).until(() ->
                jdbc.sql("""
                        SELECT count(*) FROM processed_events pe JOIN outbox o ON o.id = pe.event_id
                         WHERE pe.consumer = 'analytics' AND o.aggregate_id = :id
                        """).param("id", p.id()).query(Long.class).single() == 3);
    }

    @Test
    void consumers_ignore_redelivered_events() throws Exception {
        ProcessedEvents processedEvents = new ProcessedEvents(jdbc);
        long fakeEventId = -Math.abs(UUID.randomUUID().getMostSignificantBits() % 1_000_000);
        assertThat(processedEvents.markProcessed("analytics", fakeEventId)).isTrue();
        assertThat(processedEvents.markProcessed("analytics", fakeEventId)).isFalse();
    }

    private Response postAs(UUID merchant, Map<String, Object> body) throws Exception {
        var h = new org.springframework.http.HttpHeaders();
        h.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
        h.set("X-Merchant-Id", merchant.toString());
        h.set("Idempotency-Key", UUID.randomUUID().toString());
        var r = http.postForEntity("/v1/payments", new org.springframework.http.HttpEntity<>(body, h), String.class);
        JsonNode node = json.readTree(r.getBody());
        return new Response(r.getStatusCode().value(), node, r.getHeaders());
    }
}
