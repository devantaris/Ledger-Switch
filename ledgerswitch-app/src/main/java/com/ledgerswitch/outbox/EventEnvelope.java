package com.ledgerswitch.outbox;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * What consumers receive on Kafka. {@code eventId} is the outbox row id: unique and stable
 * across redeliveries, so consumers deduplicate on it.
 */
public record EventEnvelope(long eventId, String eventType, String aggregateType, UUID aggregateId,
                            OffsetDateTime occurredAt, JsonNode data) {
}
