package com.ledgerswitch.mockpsp;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.stereotype.Service;

/** In-memory PSP engine shared by all simulated providers. */
@Service
public class PspSimulator {

    public static final class PspDownException extends RuntimeException {
    }

    public static final class PspErrorException extends RuntimeException {
    }

    public static final class NotFoundException extends RuntimeException {
    }

    public record ChargeOutcome(Charge.View charge, boolean declined) {
    }

    public record RefundOutcome(Charge.RefundRecord refund, boolean failed) {
    }

    private static final String[] DECLINE_CODES = {
            "DO_NOT_HONOR", "DO_NOT_HONOR", "DO_NOT_HONOR", "ISSUER_UNAVAILABLE", "INSUFFICIENT_FUNDS"};

    private final MockPspProperties props;
    private final WebhookSender webhooks;
    private final Map<String, Behavior> behaviors = new ConcurrentHashMap<>();
    private final Map<String, Charge> byPspRef = new ConcurrentHashMap<>();
    private final Map<String, Charge> byMerchantRef = new ConcurrentHashMap<>();   // key: psp + '|' + ref
    private final Map<String, Charge.RefundRecord> refundsByRef = new ConcurrentHashMap<>();
    private final Map<String, Charge> chargeByRefundRef = new ConcurrentHashMap<>();
    // Seeded from the clock so references stay unique across restarts, like a real PSP's.
    private final AtomicLong sequence = new AtomicLong(System.currentTimeMillis() * 1_000);

    public PspSimulator(MockPspProperties props, WebhookSender webhooks) {
        this.props = props;
        this.webhooks = webhooks;
        resetBehaviors();
    }

    public void resetBehaviors() {
        double[] rates = {0.95, 0.90, 0.85};
        int[] p50 = {80, 120, 150};
        int[] p99 = {600, 900, 1200};
        List<String> psps = props.psps();
        for (int i = 0; i < psps.size(); i++) {
            int k = Math.min(i, rates.length - 1);
            behaviors.put(psps.get(i), Behavior.healthy(rates[k], p50[k], p99[k]));
        }
    }

    public void resetAll() {
        resetBehaviors();
        byPspRef.clear();
        byMerchantRef.clear();
        refundsByRef.clear();
        chargeByRefundRef.clear();
    }

    public Map<String, Behavior> behaviors() {
        return new LinkedHashMap<>(behaviors);
    }

    public Behavior behavior(String psp) {
        Behavior b = behaviors.get(psp);
        if (b == null) {
            throw new NotFoundException();
        }
        return b;
    }

    public Behavior update(String psp, Behavior.Patch patch) {
        return behaviors.compute(psp, (k, v) -> Objects.requireNonNull(v, "unknown psp").merge(patch));
    }

    // ------------------------------------------------------------------ charges

    public ChargeOutcome charge(String psp, String merchantReference, long amount, String currency, boolean capture) {
        Behavior b = behavior(psp);
        if (b.down()) {
            throw new PspDownException();
        }
        Charge existing = byMerchantRef.get(psp + "|" + merchantReference);
        if (existing != null) {
            // Idempotent on the merchant reference, like real PSPs' idempotency keys.
            return new ChargeOutcome(existing.view(), "DECLINED".equals(existing.status));
        }
        sleep(LatencySampler.sampleMs(b.latencyP50Ms(), b.latencyP99Ms()));

        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        if (rnd.nextDouble() < b.errorRate()) {
            throw new PspErrorException();
        }
        boolean approved = rnd.nextDouble() < b.successRate();
        String ref = psp.toLowerCase().replace("_", "") + "_ch_" + sequence.incrementAndGet();
        Charge c = approved
                ? new Charge(psp, ref, merchantReference, amount, currency, capture ? "CAPTURED" : "AUTHORIZED", null)
                : new Charge(psp, ref, merchantReference, amount, currency, "DECLINED",
                DECLINE_CODES[rnd.nextInt(DECLINE_CODES.length)]);

        Charge raced = byMerchantRef.putIfAbsent(psp + "|" + merchantReference, c);
        if (raced != null) {
            return new ChargeOutcome(raced.view(), "DECLINED".equals(raced.status));
        }
        byPspRef.put(ref, c);

        List<WebhookSender.Event> events = new ArrayList<>();
        if (approved) {
            events.add(WebhookSender.event("charge.authorized", c, null, amount, "AUTHORIZED", null));
            if (capture) {
                events.add(WebhookSender.event("charge.captured", c, null, amount, "CAPTURED", null));
            }
        } else {
            events.add(WebhookSender.event("charge.declined", c, null, amount, "DECLINED", c.declineCode));
        }
        webhooks.send(psp, b, events);

        if (approved && rnd.nextDouble() < b.timeoutRate()) {
            // The money moved, but the client will give up before hearing about it.
            sleep(b.timeoutDelayMs());
        }
        return new ChargeOutcome(c.view(), !approved);
    }

    public Charge.View capture(String psp, String pspReference, long amount) {
        Behavior b = behavior(psp);
        if (b.down()) {
            throw new PspDownException();
        }
        Charge c = find(psp, pspReference);
        sleep(LatencySampler.sampleMs(b.latencyP50Ms(), b.latencyP99Ms()));
        synchronized (c) {
            if ("AUTHORIZED".equals(c.status)) {
                c.status = "CAPTURED";
                c.capturedAt = java.time.Instant.now();
                webhooks.send(psp, b, List.of(WebhookSender.event("charge.captured", c, null, c.amount, "CAPTURED",
                        null)));
            } else if (!"CAPTURED".equals(c.status)) {
                throw new IllegalStateException("charge is " + c.status);
            }
        }
        return c.view();
    }

    public Optional<Charge.View> findByMerchantReference(String psp, String merchantReference) {
        behavior(psp);
        return Optional.ofNullable(byMerchantRef.get(psp + "|" + merchantReference)).map(Charge::view);
    }

    public Charge.View get(String psp, String pspReference) {
        return find(psp, pspReference).view();
    }

    // ------------------------------------------------------------------ refunds

    public RefundOutcome refund(String psp, String pspReference, String refundReference, long amount) {
        Behavior b = behavior(psp);
        if (b.down()) {
            throw new PspDownException();
        }
        Charge.RefundRecord existing = refundsByRef.get(psp + "|" + refundReference);
        if (existing != null) {
            return new RefundOutcome(existing, "FAILED".equals(existing.status()));
        }
        Charge c = find(psp, pspReference);
        sleep(LatencySampler.sampleMs(b.latencyP50Ms(), b.latencyP99Ms()));
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        if (rnd.nextDouble() < b.errorRate()) {
            throw new PspErrorException();
        }
        Charge.RefundRecord r;
        synchronized (c) {
            existing = refundsByRef.get(psp + "|" + refundReference);
            if (existing != null) {
                return new RefundOutcome(existing, "FAILED".equals(existing.status()));
            }
            String ref = psp.toLowerCase().replace("_", "") + "_rf_" + sequence.incrementAndGet();
            boolean ok = "CAPTURED".equals(c.status) && c.refundedAmount + amount <= c.amount;
            r = new Charge.RefundRecord(refundReference, ref, amount, ok ? "SUCCEEDED" : "FAILED",
                    ok ? null : "REFUND_NOT_ALLOWED", java.time.Instant.now());
            if (ok) {
                c.refundedAmount += amount;
            }
            c.refunds.add(r);
            refundsByRef.put(psp + "|" + refundReference, r);
            chargeByRefundRef.put(psp + "|" + refundReference, c);
        }
        webhooks.send(psp, b, List.of(WebhookSender.event(
                "SUCCEEDED".equals(r.status()) ? "refund.succeeded" : "refund.failed", c, refundReference, amount,
                r.status(), r.declineCode())));
        if ("SUCCEEDED".equals(r.status()) && rnd.nextDouble() < b.timeoutRate()) {
            sleep(b.timeoutDelayMs());
        }
        return new RefundOutcome(r, "FAILED".equals(r.status()));
    }

    public Optional<Charge.RefundRecord> findRefund(String psp, String refundReference) {
        behavior(psp);
        return Optional.ofNullable(refundsByRef.get(psp + "|" + refundReference));
    }

    // ------------------------------------------------------------------ settlement

    /**
     * Daily settlement file: every charge captured on {@code date} (UTC), with deliberately injected
     * mistakes. The injection is seeded per (psp, charge, date), so downloading the same file twice
     * gives the same rows, exactly like a real file that does not change once published.
     */
    public String settlementCsv(String psp, LocalDate date) {
        Behavior b = behavior(psp);
        StringBuilder csv = new StringBuilder("psp_reference,merchant_reference,type,amount,currency,captured_at\n");
        byPspRef.values().stream()
                .filter(c -> c.psp.equals(psp) && c.capturedAt != null)
                .filter(c -> c.capturedAt.atZone(ZoneOffset.UTC).toLocalDate().equals(date))
                .sorted(Comparator.comparing(c -> c.capturedAt))
                .forEach(c -> {
                    Random seeded = new Random(Objects.hash(psp, c.pspReference, date.toString()));
                    if (seeded.nextDouble() < b.settlementMissingRate()) {
                        return; // row lost
                    }
                    long amount = c.amount;
                    if (seeded.nextDouble() < b.settlementWrongAmountRate()) {
                        amount += 1 + seeded.nextInt(500); // fat-fingered amount
                    }
                    csv.append(c.pspReference).append(',').append(c.merchantReference).append(",CAPTURE,")
                            .append(amount).append(',').append(c.currency).append(',').append(c.capturedAt).append('\n');
                });
        return csv.toString();
    }

    private Charge find(String psp, String pspReference) {
        Charge c = byPspRef.get(pspReference);
        if (c == null || !c.psp.equals(psp)) {
            throw new NotFoundException();
        }
        return c;
    }

    private static void sleep(long ms) {
        if (ms <= 0) {
            return;
        }
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
