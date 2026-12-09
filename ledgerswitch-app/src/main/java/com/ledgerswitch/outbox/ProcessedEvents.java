package com.ledgerswitch.outbox;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Consumer-side deduplication table for at-least-once delivery. */
@Component
public class ProcessedEvents {

    private final JdbcClient jdbc;

    public ProcessedEvents(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public boolean alreadyProcessed(String consumer, long eventId) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM processed_events WHERE consumer = :c AND event_id = :e)")
                .param("c", consumer).param("e", eventId).query(Boolean.class).single();
    }

    /** @return true if this call recorded the event (first time), false if it was already recorded */
    public boolean markProcessed(String consumer, long eventId) {
        return jdbc.sql("""
                INSERT INTO processed_events (consumer, event_id) VALUES (:c, :e) ON CONFLICT DO NOTHING
                """).param("c", consumer).param("e", eventId).update() == 1;
    }
}
