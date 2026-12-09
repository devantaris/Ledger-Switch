package com.ledgerswitch.routing;

import java.time.Duration;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("ledgerswitch.routing")
public record RoutingProperties(
        @DefaultValue("SUCCESS_RATE") Strategy strategy,
        @DefaultValue("5m") Duration window,
        @DefaultValue("10s") Duration bucket,
        @DefaultValue("3") int maxAttempts,
        @DefaultValue({"INSUFFICIENT_FUNDS", "STOLEN_CARD", "INVALID_CARD", "EXPIRED_CARD"})
        Set<String> nonRetryableDeclineCodes,
        CircuitBreaker circuitBreaker) {

    public enum Strategy {
        SUCCESS_RATE, THOMPSON
    }

    public record CircuitBreaker(
            @DefaultValue("20") int slidingWindowSize,
            @DefaultValue("10") int minimumNumberOfCalls,
            @DefaultValue("50") float failureRateThreshold,
            @DefaultValue("30s") Duration waitDurationInOpenState,
            @DefaultValue("3") int permittedCallsInHalfOpenState) {
    }
}
