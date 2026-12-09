package com.ledgerswitch.outbox;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("ledgerswitch.outbox")
public record OutboxProperties(@DefaultValue("payment-events") String topic, Relay relay) {

    public record Relay(@DefaultValue("true") boolean enabled, @DefaultValue("200ms") Duration interval,
                        @DefaultValue("200") int batchSize) {
    }
}
