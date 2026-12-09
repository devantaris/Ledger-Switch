package com.ledgerswitch.mockpsp;

import java.util.concurrent.ThreadLocalRandom;

/** Log-normal latency with the given median and p99, which is roughly how real network latency is shaped. */
final class LatencySampler {

    private static final double Z99 = 2.326;

    private LatencySampler() {
    }

    static long sampleMs(int p50, int p99) {
        if (p50 <= 0) {
            return 0;
        }
        double mu = Math.log(p50);
        double sigma = Math.max(0.0, (Math.log(Math.max(p99, p50)) - mu) / Z99);
        double v = Math.exp(mu + sigma * ThreadLocalRandom.current().nextGaussian());
        return Math.min((long) v, 30_000);
    }
}
