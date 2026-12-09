package com.ledgerswitch.outbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Example downstream consumer: business metrics from the event stream. The dedup insert makes
 * redelivered events count once.
 */
@Component
public class AnalyticsConsumer {

    static final String CONSUMER = "analytics";

    private final ObjectMapper json;
    private final ProcessedEvents processed;
    private final MeterRegistry meters;
    private final org.springframework.jdbc.core.simple.JdbcClient jdbc;

    public AnalyticsConsumer(ObjectMapper json, ProcessedEvents processed, MeterRegistry meters,
                             org.springframework.jdbc.core.simple.JdbcClient jdbc) {
        this.json = json;
        this.processed = processed;
        this.meters = meters;
        this.jdbc = jdbc;
    }

    @KafkaListener(topics = "${ledgerswitch.outbox.topic}", groupId = CONSUMER)
    @Transactional
    public void onEvent(String value) throws Exception {
        EventEnvelope env = json.readValue(value, EventEnvelope.class);
        // Metrics-only bookkeeping: an asynchronous commit (no WAL fsync wait) is an acceptable trade here.
        // Money-moving transactions always keep synchronous_commit = on.
        jdbc.sql("SET LOCAL synchronous_commit = off").update();
        if (!processed.markProcessed(CONSUMER, env.eventId())) {
            return; // duplicate delivery
        }
        meters.counter("ledgerswitch.events", "type", env.eventType()).increment();
        if ("payment.captured".equals(env.eventType())) {
            String psp = env.data().path("psp").asText("unknown");
            meters.counter("ledgerswitch.captured.amount", "currency", env.data().path("currency").asText(), "psp", psp)
                    .increment(env.data().path("amount").asLong());
        }
    }
}
