package com.ledgerswitch.routing;

import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * Lock-free success/failure counts over a sliding time window, kept as a ring of
 * fixed-size buckets (e.g. 30 x 10s = 5 minutes). Old buckets are lazily zeroed
 * when the ring wraps around to them.
 */
public final class SlidingWindowStats {

    private final Clock clock;
    private final long bucketMillis;
    private final int buckets;
    private final AtomicLongArray epochs;     // which bucket-epoch each slot currently holds
    private final AtomicLongArray successes;
    private final AtomicLongArray failures;
    private final AtomicLongArray latencySum;

    public SlidingWindowStats(Duration window, Duration bucket, Clock clock) {
        this.clock = clock;
        this.bucketMillis = bucket.toMillis();
        this.buckets = (int) Math.max(1, window.toMillis() / bucketMillis);
        this.epochs = new AtomicLongArray(buckets);
        this.successes = new AtomicLongArray(buckets);
        this.failures = new AtomicLongArray(buckets);
        this.latencySum = new AtomicLongArray(buckets);
    }

    public void record(boolean success, long latencyMs) {
        long epoch = clock.millis() / bucketMillis;
        int slot = (int) (epoch % buckets);
        long current = epochs.get(slot);
        if (current != epoch && epochs.compareAndSet(slot, current, epoch)) {
            successes.set(slot, 0);
            failures.set(slot, 0);
            latencySum.set(slot, 0);
        }
        (success ? successes : failures).incrementAndGet(slot);
        latencySum.addAndGet(slot, latencyMs);
    }

    public Snapshot snapshot() {
        long nowEpoch = clock.millis() / bucketMillis;
        long s = 0;
        long f = 0;
        long lat = 0;
        for (int i = 0; i < buckets; i++) {
            if (nowEpoch - epochs.get(i) < buckets) {
                s += successes.get(i);
                f += failures.get(i);
                lat += latencySum.get(i);
            }
        }
        return new Snapshot(s, f, (s + f) == 0 ? 0 : lat / (s + f));
    }

    public void reset() {
        for (int i = 0; i < buckets; i++) {
            epochs.set(i, 0);
            successes.set(i, 0);
            failures.set(i, 0);
            latencySum.set(i, 0);
        }
    }

    public record Snapshot(long successes, long failures, long avgLatencyMs) {
        public long total() {
            return successes + failures;
        }

        /** Laplace-smoothed success rate, so a PSP with 1/1 does not beat one with 950/1000. */
        public double smoothedSuccessRate() {
            return (successes + 1.0) / (total() + 2.0);
        }
    }
}
