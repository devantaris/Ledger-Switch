package com.ledgerswitch.idempotency;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("ledgerswitch.idempotency")
public record IdempotencyProperties(@DefaultValue("30s") Duration lockTtl, Cache cache) {

    public record Cache(@DefaultValue("true") boolean enabled, @DefaultValue("24h") Duration ttl) {
    }
}
