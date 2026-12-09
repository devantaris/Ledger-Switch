package com.ledgerswitch.routing;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import org.junit.jupiter.api.Test;

class RoutingStrategyTest {

    private static SlidingWindowStats.Snapshot stats(long ok, long fail) {
        return new SlidingWindowStats.Snapshot(ok, fail, 100);
    }

    @Test
    void success_rate_prefers_the_healthier_psp() {
        var ranked = new SuccessRateStrategy().rank(List.of("A", "B", "C"),
                Map.of("A", stats(40, 60), "B", stats(95, 5), "C", stats(80, 20)));
        assertThat(ranked).containsExactly("B", "C", "A");
    }

    @Test
    void success_rate_does_not_trust_tiny_samples() {
        // 1/1 (smoothed 0.67) must not beat 950/1000 (smoothed ~0.95)
        var ranked = new SuccessRateStrategy().rank(List.of("A", "B"), Map.of("A", stats(1, 0), "B", stats(950, 50)));
        assertThat(ranked).first().isEqualTo("B");
    }

    @Test
    void ties_keep_the_configured_order() {
        var ranked = new SuccessRateStrategy().rank(List.of("A", "B", "C"),
                Map.of("A", stats(0, 0), "B", stats(0, 0), "C", stats(0, 0)));
        assertThat(ranked).containsExactly("A", "B", "C");
    }

    @Test
    void thompson_sampling_mostly_exploits_but_still_explores() {
        var strategy = new ThompsonSamplingStrategy(new SplittableRandom(42));
        Map<String, SlidingWindowStats.Snapshot> s = Map.of("A", stats(90, 10), "B", stats(3, 2));
        int aFirst = 0;
        for (int i = 0; i < 2_000; i++) {
            if (strategy.rank(List.of("A", "B"), s).getFirst().equals("A")) {
                aFirst++;
            }
        }
        assertThat(aFirst).isGreaterThan(1_700);   // exploit the clearly better PSP...
        assertThat(aFirst).isLessThan(2_000);      // ...but keep probing the uncertain one
    }

    @Test
    void beta_sampler_has_the_right_mean() {
        var rnd = new SplittableRandom(7);
        double sum = 0;
        int n = 20_000;
        for (int i = 0; i < n; i++) {
            sum += BetaSampler.sample(rnd, 3, 7);
        }
        assertThat(sum / n).isBetween(0.29, 0.31);
    }

    @Test
    void sliding_window_forgets_old_buckets() {
        MutableClock clock = new MutableClock();
        SlidingWindowStats w = new SlidingWindowStats(Duration.ofSeconds(60), Duration.ofSeconds(10), clock);
        w.record(false, 10);
        w.record(false, 10);
        clock.advance(Duration.ofSeconds(30));
        w.record(true, 10);
        assertThat(w.snapshot().total()).isEqualTo(3);

        clock.advance(Duration.ofSeconds(40)); // first two failures are now > 60s old
        assertThat(w.snapshot().failures()).isZero();
        assertThat(w.snapshot().successes()).isEqualTo(1);

        clock.advance(Duration.ofSeconds(60));
        assertThat(w.snapshot().total()).isZero();
    }

    static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-01-01T00:00:00Z");

        void advance(Duration d) {
            now = now.plus(d);
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
