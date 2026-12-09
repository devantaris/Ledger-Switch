package com.ledgerswitch.support;

import com.ledgerswitch.psp.AuthorizeCommand;
import com.ledgerswitch.psp.PspClient;
import com.ledgerswitch.psp.PspLookup;
import com.ledgerswitch.psp.PspResult;
import com.ledgerswitch.psp.SettlementRow;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * In-memory PSP with scriptable behaviour. Like a real PSP it deduplicates charges on the
 * merchant reference and refunds on the refund id, so we can count real "money movements".
 */
public class FakePspClient implements PspClient {

    public enum Mode {
        APPROVE, DECLINE, DECLINE_NON_RETRYABLE, TIMEOUT_CHARGED, TIMEOUT_NOT_CHARGED, CONNECT_FAIL, ERROR_5XX
    }

    public record Charge(String psp, String pspReference, UUID merchantReference, long amount, String status,
                         String declineCode) {
    }

    public record RefundRec(UUID refundId, String pspRefundReference, long amount, String status) {
    }

    private final Map<String, Deque<Mode>> scripted = new ConcurrentHashMap<>();
    private final Map<String, Mode> defaults = new ConcurrentHashMap<>();
    private final Map<UUID, Charge> charges = new ConcurrentHashMap<>();
    private final Map<UUID, RefundRec> refunds = new ConcurrentHashMap<>();
    private final Deque<Mode> refundScript = new ConcurrentLinkedDeque<>();
    private final AtomicInteger authorizeCalls = new AtomicInteger();
    private final AtomicInteger sequence = new AtomicInteger();
    private volatile long latencyMs;
    private volatile boolean lookupsUnavailable;
    private volatile List<SettlementRow> settlementOverride;

    public void reset() {
        scripted.clear();
        defaults.clear();
        charges.clear();
        refunds.clear();
        refundScript.clear();
        authorizeCalls.set(0);
        latencyMs = 0;
        lookupsUnavailable = false;
        settlementOverride = null;
    }

    /** Forget scripted behaviour but keep the PSP's record of charges and refunds. */
    public void clearScripts() {
        scripted.clear();
        defaults.clear();
        refundScript.clear();
    }

    public java.util.Collection<RefundRec> allRefunds() {
        return refunds.values();
    }

    /** Next calls to {@code psp} behave as given, in order; afterwards the default applies. */
    public FakePspClient script(String psp, Mode... modes) {
        scripted.computeIfAbsent(psp, p -> new ConcurrentLinkedDeque<>()).addAll(List.of(modes));
        return this;
    }

    public FakePspClient defaultMode(String psp, Mode mode) {
        defaults.put(psp, mode);
        return this;
    }

    public FakePspClient scriptRefund(Mode... modes) {
        refundScript.addAll(List.of(modes));
        return this;
    }

    public void latency(long ms) {
        this.latencyMs = ms;
    }

    public void lookupsUnavailable(boolean v) {
        this.lookupsUnavailable = v;
    }

    public void settlement(List<SettlementRow> rows) {
        this.settlementOverride = rows;
    }

    public int authorizeCalls() {
        return authorizeCalls.get();
    }

    /** Charges where money actually moved at the PSP. */
    public List<Charge> successfulCharges() {
        return charges.values().stream().filter(c -> !"DECLINED".equals(c.status())).toList();
    }

    public Charge chargeFor(UUID merchantReference) {
        return charges.get(merchantReference);
    }

    /** Simulates something happening at the PSP that we did not hear about (e.g. a charge from a lost response). */
    public void putCharge(Charge c) {
        charges.put(c.merchantReference(), c);
    }

    private Mode next(String psp) {
        Deque<Mode> q = scripted.get(psp);
        Mode m = q == null ? null : q.poll();
        return m != null ? m : defaults.getOrDefault(psp, Mode.APPROVE);
    }

    @Override
    public PspResult authorize(String psp, AuthorizeCommand cmd) {
        authorizeCalls.incrementAndGet();
        sleep();
        Charge existing = charges.get(cmd.merchantReference());
        if (existing != null) {
            return toResult(existing);
        }
        String ref = psp + "_" + sequence.incrementAndGet() + "_" + cmd.merchantReference().toString().substring(0, 8);
        String okStatus = cmd.capture() ? "CAPTURED" : "AUTHORIZED";
        return switch (next(psp)) {
            case APPROVE -> toResult(store(new Charge(psp, ref, cmd.merchantReference(), cmd.amount(), okStatus, null)));
            case DECLINE -> toResult(store(new Charge(psp, ref, cmd.merchantReference(), cmd.amount(), "DECLINED",
                    "DO_NOT_HONOR")));
            case DECLINE_NON_RETRYABLE -> toResult(store(new Charge(psp, ref, cmd.merchantReference(), cmd.amount(),
                    "DECLINED", "INSUFFICIENT_FUNDS")));
            case TIMEOUT_CHARGED -> {
                store(new Charge(psp, ref, cmd.merchantReference(), cmd.amount(), okStatus, null));
                yield new PspResult.Ambiguous("TIMEOUT_OR_IO");
            }
            case TIMEOUT_NOT_CHARGED -> new PspResult.Ambiguous("TIMEOUT_OR_IO");
            case ERROR_5XX -> new PspResult.Ambiguous("HTTP_500");
            case CONNECT_FAIL -> new PspResult.NotSent("CONNECT_FAILED");
        };
    }

    @Override
    public PspResult capture(String psp, String pspReference, long amount) {
        for (Map.Entry<UUID, Charge> e : charges.entrySet()) {
            Charge c = e.getValue();
            if (c.pspReference().equals(pspReference)) {
                Charge captured = new Charge(c.psp(), c.pspReference(), c.merchantReference(), c.amount(), "CAPTURED",
                        null);
                charges.put(e.getKey(), captured);
                return toResult(captured);
            }
        }
        return new PspResult.Declined("NO_SUCH_CHARGE", null);
    }

    @Override
    public PspLookup lookupCharge(String psp, UUID merchantReference) {
        if (lookupsUnavailable) {
            return new PspLookup.Unavailable("TEST");
        }
        Charge c = charges.get(merchantReference);
        return c == null ? new PspLookup.NotFound()
                : new PspLookup.Found(c.pspReference(), c.status(), c.amount(), c.declineCode());
    }

    @Override
    public PspResult refund(String psp, String pspReference, UUID refundId, long amount) {
        sleep();
        RefundRec existing = refunds.get(refundId);
        if (existing != null) {
            return new PspResult.Approved(existing.pspRefundReference(), PspResult.ChargeStatus.SUCCEEDED);
        }
        Mode m = refundScript.poll();
        if (m == null) {
            m = Mode.APPROVE;
        }
        String ref = "RF_" + sequence.incrementAndGet();
        return switch (m) {
            case APPROVE -> {
                refunds.put(refundId, new RefundRec(refundId, ref, amount, "SUCCEEDED"));
                yield new PspResult.Approved(ref, PspResult.ChargeStatus.SUCCEEDED);
            }
            case TIMEOUT_CHARGED -> {
                refunds.put(refundId, new RefundRec(refundId, ref, amount, "SUCCEEDED"));
                yield new PspResult.Ambiguous("TIMEOUT_OR_IO");
            }
            case CONNECT_FAIL -> new PspResult.NotSent("CONNECT_FAILED");
            case TIMEOUT_NOT_CHARGED, ERROR_5XX -> new PspResult.Ambiguous("TIMEOUT_OR_IO");
            default -> new PspResult.Declined("REFUND_DECLINED", null);
        };
    }

    public int successfulRefunds() {
        return refunds.size();
    }

    @Override
    public PspLookup lookupRefund(String psp, UUID refundId) {
        if (lookupsUnavailable) {
            return new PspLookup.Unavailable("TEST");
        }
        RefundRec r = refunds.get(refundId);
        return r == null ? new PspLookup.NotFound() : new PspLookup.Found(r.pspRefundReference(), r.status(), r.amount(), null);
    }

    @Override
    public List<SettlementRow> settlement(String psp, LocalDate date) {
        if (settlementOverride != null) {
            return settlementOverride.stream().filter(r -> r.pspReference().startsWith(psp)).toList();
        }
        List<SettlementRow> rows = new ArrayList<>();
        charges.values().stream().filter(c -> c.psp().equals(psp) && "CAPTURED".equals(c.status()))
                .forEach(c -> rows.add(new SettlementRow(c.pspReference(), c.merchantReference().toString(), "CAPTURE",
                        c.amount(), "INR")));
        return rows;
    }

    private Charge store(Charge c) {
        Charge prev = charges.putIfAbsent(c.merchantReference(), c);
        return prev != null ? prev : c;
    }

    private static PspResult toResult(Charge c) {
        return switch (c.status()) {
            case "AUTHORIZED" -> new PspResult.Approved(c.pspReference(), PspResult.ChargeStatus.AUTHORIZED);
            case "CAPTURED" -> new PspResult.Approved(c.pspReference(), PspResult.ChargeStatus.CAPTURED);
            default -> new PspResult.Declined(c.declineCode(), c.pspReference());
        };
    }

    private void sleep() {
        long ms = latencyMs;
        if (ms > 0) {
            try {
                Thread.sleep(ms);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
