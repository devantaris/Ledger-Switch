package com.ledgerswitch.routing;

import java.util.random.RandomGenerator;

/** Beta(a, b) sampling via two Gamma draws (Marsaglia-Tsang), no external math library needed. */
final class BetaSampler {

    private BetaSampler() {
    }

    static double sample(RandomGenerator rnd, double a, double b) {
        double x = gamma(rnd, a);
        double y = gamma(rnd, b);
        return x / (x + y);
    }

    static double gamma(RandomGenerator rnd, double shape) {
        if (shape < 1) {
            // Boost: Gamma(a) = Gamma(a + 1) * U^(1/a)
            return gamma(rnd, shape + 1) * Math.pow(rnd.nextDouble(), 1.0 / shape);
        }
        double d = shape - 1.0 / 3.0;
        double c = 1.0 / Math.sqrt(9 * d);
        while (true) {
            double x = rnd.nextGaussian();
            double v = 1 + c * x;
            if (v <= 0) {
                continue;
            }
            v = v * v * v;
            double u = rnd.nextDouble();
            if (u < 1 - 0.0331 * x * x * x * x || Math.log(u) < 0.5 * x * x + d * (1 - v + Math.log(v))) {
                return d * v;
            }
        }
    }
}
