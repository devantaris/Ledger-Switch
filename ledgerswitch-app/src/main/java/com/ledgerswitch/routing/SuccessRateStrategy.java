package com.ledgerswitch.routing;

import java.util.Comparator;
import java.util.List;
import java.util.Map;

/** Routing V1: greedy on the smoothed success rate over the sliding window; latency breaks ties. */
public class SuccessRateStrategy implements RoutingStrategy {

    @Override
    public List<String> rank(List<String> candidates, Map<String, SlidingWindowStats.Snapshot> stats) {
        Comparator<String> bySuccess = Comparator.comparingDouble(p -> stats.get(p).smoothedSuccessRate());
        Comparator<String> byLatency = Comparator.comparingLong(p -> stats.get(p).avgLatencyMs());
        return candidates.stream().sorted(bySuccess.reversed().thenComparing(byLatency)).toList();
    }
}
