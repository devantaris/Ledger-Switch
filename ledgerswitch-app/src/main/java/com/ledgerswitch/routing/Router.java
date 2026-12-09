package com.ledgerswitch.routing;

import com.ledgerswitch.psp.PspProperties;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.micrometer.tagged.TaggedCircuitBreakerMetrics;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.random.RandomGenerator;
import org.springframework.stereotype.Component;

/**
 * Chooses the PSP order for a payment: PSPs whose circuit breaker is OPEN are excluded,
 * the rest are ranked by the configured strategy using sliding-window success stats.
 */
@Component
public class Router {

    private final List<String> psps;
    private final Map<String, SlidingWindowStats> stats = new LinkedHashMap<>();
    private final CircuitBreakerRegistry breakers;
    private final MeterRegistry meters;
    private final Map<RoutingProperties.Strategy, RoutingStrategy> strategies;
    private volatile RoutingProperties.Strategy strategy;
    private final Map<String, io.micrometer.core.instrument.Counter> decisionCounters = new ConcurrentHashMap<>();

    public Router(PspProperties pspProps, RoutingProperties props, MeterRegistry meters) {
        this.psps = pspProps.names();
        this.meters = meters;
        this.strategy = props.strategy();
        this.strategies = Map.of(
                RoutingProperties.Strategy.SUCCESS_RATE, new SuccessRateStrategy(),
                RoutingProperties.Strategy.THOMPSON, new ThompsonSamplingStrategy(RandomGenerator.getDefault()));

        RoutingProperties.CircuitBreaker cb = props.circuitBreaker();
        CircuitBreakerConfig config = CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(cb.slidingWindowSize())
                .minimumNumberOfCalls(cb.minimumNumberOfCalls())
                .failureRateThreshold(cb.failureRateThreshold())
                .waitDurationInOpenState(cb.waitDurationInOpenState())
                .permittedNumberOfCallsInHalfOpenState(cb.permittedCallsInHalfOpenState())
                .automaticTransitionFromOpenToHalfOpenEnabled(true)
                .build();
        this.breakers = CircuitBreakerRegistry.of(config);
        TaggedCircuitBreakerMetrics.ofCircuitBreakerRegistry(breakers).bindTo(meters);

        for (String psp : psps) {
            SlidingWindowStats window = new SlidingWindowStats(props.window(), props.bucket(), Clock.systemUTC());
            stats.put(psp, window);
            breakers.circuitBreaker(psp);
            Gauge.builder("ledgerswitch.routing.success_rate", window, w -> w.snapshot().smoothedSuccessRate())
                    .tag("psp", psp).register(meters);
        }
    }

    public List<String> rank(Set<String> exclude) {
        List<String> candidates = psps.stream()
                .filter(p -> !exclude.contains(p))
                .filter(p -> isAvailable(breakers.circuitBreaker(p).getState()))
                .toList();
        return strategies.get(strategy).rank(candidates, snapshots());
    }

    public void recordDecision(String psp) {
        decisionCounters.computeIfAbsent(psp, p -> meters.counter("ledgerswitch.routing.decisions", "psp", p)).increment();
    }

    public void recordOutcome(String psp, boolean success, long latencyMs) {
        stats.get(psp).record(success, latencyMs);
    }

    public CircuitBreaker breaker(String psp) {
        return breakers.circuitBreaker(psp);
    }

    public Map<String, SlidingWindowStats.Snapshot> snapshots() {
        Map<String, SlidingWindowStats.Snapshot> m = new LinkedHashMap<>();
        stats.forEach((k, v) -> m.put(k, v.snapshot()));
        return m;
    }

    public RoutingProperties.Strategy strategy() {
        return strategy;
    }

    public void setStrategy(RoutingProperties.Strategy strategy) {
        this.strategy = strategy;
    }

    public List<String> psps() {
        return psps;
    }

    /** Test/admin hook: forget all history and close all breakers. */
    public void reset() {
        stats.values().forEach(SlidingWindowStats::reset);
        psps.forEach(p -> breakers.circuitBreaker(p).reset());
    }

    private static boolean isAvailable(CircuitBreaker.State s) {
        return s != CircuitBreaker.State.OPEN && s != CircuitBreaker.State.FORCED_OPEN;
    }
}
