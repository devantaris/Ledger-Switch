package com.ledgerswitch.outbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Publishes committed outbox rows to Kafka. If Kafka is down, rows simply accumulate (payments keep
 * working) and are sent when it recovers. A crash between "sent" and "marked published" re-sends the
 * batch: delivery is at-least-once, and consumers deduplicate on {@link EventEnvelope#eventId()}.
 */
@Component
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final KafkaTemplate<String, String> kafka;
    private final ObjectMapper json;
    private final OutboxProperties props;

    public OutboxRelay(JdbcClient jdbc, TransactionTemplate tx, KafkaTemplate<String, String> kafka, ObjectMapper json,
                       OutboxProperties props, MeterRegistry meters) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.kafka = kafka;
        this.json = json;
        this.props = props;
        Gauge.builder("ledgerswitch.outbox.unpublished", this, OutboxRelay::unpublishedCount).register(meters);
    }

    private record Row(long id, String aggregateType, UUID aggregateId, String eventType, String payload,
                       OffsetDateTime createdAt) {
    }

    @Scheduled(fixedDelayString = "${ledgerswitch.outbox.relay.interval:200ms}")
    public void tick() {
        if (!props.relay().enabled()) {
            return;
        }
        try {
            while (publishBatch() == props.relay().batchSize()) {
                // keep draining while there is a backlog
            }
        } catch (RuntimeException e) {
            log.warn("Outbox relay failed, will retry: {}", e.getMessage());
        }
    }

    /** Publishes one batch; returns how many rows were published. */
    public int publishBatch() {
        Integer published = tx.execute(status -> {
            // SKIP LOCKED: several app instances can relay concurrently without sending a row twice.
            List<Row> rows = jdbc.sql("""
                    SELECT id, aggregate_type, aggregate_id, event_type, payload::text AS payload, created_at
                      FROM outbox WHERE published_at IS NULL
                     ORDER BY id LIMIT :n FOR UPDATE SKIP LOCKED
                    """)
                    .param("n", props.relay().batchSize())
                    .query((rs, i) -> new Row(rs.getLong("id"), rs.getString("aggregate_type"),
                            rs.getObject("aggregate_id", UUID.class), rs.getString("event_type"),
                            rs.getString("payload"), rs.getObject("created_at", OffsetDateTime.class)))
                    .list();
            if (rows.isEmpty()) {
                return 0;
            }
            List<CompletableFuture<SendResult<String, String>>> sends = new ArrayList<>();
            for (Row r : rows) {
                sends.add(kafka.send(toRecord(r)));
            }
            try {
                CompletableFuture.allOf(sends.toArray(CompletableFuture[]::new)).get(15, TimeUnit.SECONDS);
            } catch (Exception e) {
                // Roll back: rows stay unpublished and the whole batch is retried (at-least-once).
                throw new IllegalStateException("Kafka publish failed", e);
            }
            jdbc.sql("UPDATE outbox SET published_at = now(), attempts = attempts + 1 WHERE id IN (:ids)")
                    .param("ids", rows.stream().map(Row::id).toList())
                    .update();
            return rows.size();
        });
        return published == null ? 0 : published;
    }

    private ProducerRecord<String, String> toRecord(Row r) {
        try {
            EventEnvelope env = new EventEnvelope(r.id(), r.eventType(), r.aggregateType(), r.aggregateId(),
                    r.createdAt(), json.readTree(r.payload()));
            // Key = aggregate id: all events of one payment land on one partition, in order.
            ProducerRecord<String, String> rec = new ProducerRecord<>(props.topic(), r.aggregateId().toString(),
                    json.writeValueAsString(env));
            rec.headers().add("event_id", Long.toString(r.id()).getBytes(StandardCharsets.UTF_8));
            rec.headers().add("event_type", r.eventType().getBytes(StandardCharsets.UTF_8));
            return rec;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    double unpublishedCount() {
        try {
            return jdbc.sql("SELECT count(*) FROM outbox WHERE published_at IS NULL").query(Long.class).single();
        } catch (RuntimeException e) {
            return Double.NaN;
        }
    }
}
