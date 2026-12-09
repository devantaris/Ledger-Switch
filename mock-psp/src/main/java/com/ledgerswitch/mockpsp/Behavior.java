package com.ledgerswitch.mockpsp;

/**
 * Failure knobs for one simulated PSP. All rates are probabilities in [0, 1].
 *
 * @param successRate             share of charges approved (the rest are declined)
 * @param latencyP50Ms            median response latency
 * @param latencyP99Ms            99th percentile latency (log-normal distribution between the two)
 * @param errorRate               HTTP 500 WITHOUT charging the customer
 * @param timeoutRate             charge SUCCEEDS but the response is delayed by {@code timeoutDelayMs},
 *                                so the client times out not knowing the customer was charged
 * @param timeoutDelayMs          delay used by {@code timeoutRate}
 * @param down                    every request gets HTTP 503
 * @param webhookDuplicateRate    webhook delivered twice
 * @param webhookReorderRate      events of one charge delivered in reverse order
 * @param webhookDropRate         webhook never delivered (forces status polling / reconciliation)
 * @param webhookDelayMs          base delay before a webhook is sent (late webhooks)
 * @param settlementMissingRate   row silently missing from the settlement file
 * @param settlementWrongAmountRate row present with a wrong amount
 */
public record Behavior(
        double successRate,
        int latencyP50Ms,
        int latencyP99Ms,
        double errorRate,
        double timeoutRate,
        int timeoutDelayMs,
        boolean down,
        double webhookDuplicateRate,
        double webhookReorderRate,
        double webhookDropRate,
        int webhookDelayMs,
        double settlementMissingRate,
        double settlementWrongAmountRate) {

    public static Behavior healthy(double successRate, int p50, int p99) {
        return new Behavior(successRate, p50, p99, 0.0, 0.0, 5_000, false, 0.05, 0.05, 0.0, 200, 0.02, 0.01);
    }

    /** Merge: fields present in the patch (non-null) override this behaviour. */
    public Behavior merge(Patch p) {
        return new Behavior(
                p.successRate() != null ? p.successRate() : successRate,
                p.latencyP50Ms() != null ? p.latencyP50Ms() : latencyP50Ms,
                p.latencyP99Ms() != null ? p.latencyP99Ms() : latencyP99Ms,
                p.errorRate() != null ? p.errorRate() : errorRate,
                p.timeoutRate() != null ? p.timeoutRate() : timeoutRate,
                p.timeoutDelayMs() != null ? p.timeoutDelayMs() : timeoutDelayMs,
                p.down() != null ? p.down() : down,
                p.webhookDuplicateRate() != null ? p.webhookDuplicateRate() : webhookDuplicateRate,
                p.webhookReorderRate() != null ? p.webhookReorderRate() : webhookReorderRate,
                p.webhookDropRate() != null ? p.webhookDropRate() : webhookDropRate,
                p.webhookDelayMs() != null ? p.webhookDelayMs() : webhookDelayMs,
                p.settlementMissingRate() != null ? p.settlementMissingRate() : settlementMissingRate,
                p.settlementWrongAmountRate() != null ? p.settlementWrongAmountRate() : settlementWrongAmountRate);
    }

    public record Patch(Double successRate, Integer latencyP50Ms, Integer latencyP99Ms, Double errorRate,
                        Double timeoutRate, Integer timeoutDelayMs, Boolean down, Double webhookDuplicateRate,
                        Double webhookReorderRate, Double webhookDropRate, Integer webhookDelayMs,
                        Double settlementMissingRate, Double settlementWrongAmountRate) {
    }
}
