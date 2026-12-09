package com.ledgerswitch.routing;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.random.RandomGenerator;

/**
 * Routing V2: Thompson sampling (Beta-Bernoulli multi-armed bandit). Each PSP's success
 * probability is modelled as Beta(successes + 1, failures + 1); we draw one sample per PSP
 * and rank by the draw. Strong PSPs win most of the time, while uncertain ones still get
 * occasional traffic, so a recovered PSP is rediscovered without manual intervention.
 */
public class ThompsonSamplingStrategy implements RoutingStrategy {

    private final RandomGenerator random;

    public ThompsonSamplingStrategy(RandomGenerator random) {
        this.random = random;
    }

    @Override
    public List<String> rank(List<String> candidates, Map<String, SlidingWindowStats.Snapshot> stats) {
        Map<String, Double> draws = new HashMap<>();
        for (String psp : candidates) {
            SlidingWindowStats.Snapshot s = stats.get(psp);
            draws.put(psp, BetaSampler.sample(random, s.successes() + 1.0, s.failures() + 1.0));
        }
        return candidates.stream().sorted(Comparator.comparingDouble((String p) -> draws.get(p)).reversed()).toList();
    }
}
