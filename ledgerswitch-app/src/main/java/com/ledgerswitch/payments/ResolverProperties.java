package com.ledgerswitch.payments;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * @param firstPollDelay how soon after an attempt becomes UNKNOWN the first status poll happens
 * @param notFoundGrace how long a PSP must have had the request before "not found" is trusted
 *                      (a request can still be in flight to the PSP when we first ask)
 */
@ConfigurationProperties("ledgerswitch.resolver")
public record ResolverProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("2s") Duration interval,
        @DefaultValue("2s") Duration firstPollDelay,
        @DefaultValue("60s") Duration notFoundGrace,
        @DefaultValue("30") int maxPolls) {
}
