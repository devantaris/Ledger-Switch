package com.ledgerswitch.routing;

import java.util.List;
import java.util.Map;

public interface RoutingStrategy {

    /** Orders candidate PSPs best-first. {@code candidates} is in configured (tie-break) order. */
    List<String> rank(List<String> candidates, Map<String, SlidingWindowStats.Snapshot> stats);
}
