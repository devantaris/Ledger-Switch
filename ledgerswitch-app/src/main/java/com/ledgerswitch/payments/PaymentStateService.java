package com.ledgerswitch.payments;

import com.ledgerswitch.ledger.Accounts;
import com.ledgerswitch.ledger.JournalKind;
import com.ledgerswitch.ledger.JournalRequest;
import com.ledgerswitch.ledger.LedgerService;
import com.ledgerswitch.outbox.OutboxWriter;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Every state change of a payment goes through here, in one DB transaction together with
 * its ledger journal and outbox event. All methods are idempotent and safe to call from
 * racing code paths (synchronous PSP response, webhook, status poller, reconciliation):
 * payment rows are updated with optimistic locking, ledger effects are keyed by reference.
 */
@Service
public class PaymentStateService {

    private static final Logger log = LoggerFactory.getLogger(PaymentStateService.class);
    private static final int MAX_CAS_RETRIES = 10;

    private final PaymentRepository payments;
    private final AttemptRepository attempts;
    private final RefundRepository refunds;
    private final LedgerService ledger;
    private final OutboxWriter outbox;

    public PaymentStateService(PaymentRepository payments, AttemptRepository attempts, RefundRepository refunds,
                               LedgerService ledger, OutboxWriter outbox) {
        this.payments = payments;
        this.attempts = attempts;
        this.refunds = refunds;
        this.ledger = ledger;
        this.outbox = outbox;
    }

    /** What happened when we tried to apply an event. */
    public enum Applied {
        CHANGED, ALREADY_APPLIED, IGNORED_STALE, NEEDS_REVIEW
    }

    public record PaymentEvent(UUID paymentId, UUID merchantId, String status, long amount, String currency,
                               String psp, String pspReference, String failureCode, long capturedAmount,
                               long refundedAmount) {
        static PaymentEvent of(Payment p) {
            return new PaymentEvent(p.id(), p.merchantId(), p.status().name(), p.amount(), p.currency(), p.psp(),
                    p.pspReference(), p.failureCode(), p.capturedAmount(), p.refundedAmount());
        }
    }

    public record RefundEvent(UUID refundId, UUID paymentId, UUID merchantId, long amount, String status,
                              String errorCode) {
    }

    // ------------------------------------------------------------------ creation & attempts

    @Transactional
    public void createPayment(UUID id, UUID merchantId, String merchantReference, long amount, String currency,
                              CaptureMode mode, int feeBps) {
        payments.insert(id, merchantId, merchantReference, amount, currency, mode, feeBps);
        outbox.append("payment", id, "payment.created", PaymentEvent.of(payments.get(id)));
    }

    /** Commits the attempt row BEFORE the PSP call, so a crash mid-call leaves a trace we can recover from. */
    @Transactional
    public void startAttempt(UUID paymentId, UUID attemptId, int attemptNo, String psp) {
        mutate(paymentId, p -> switch (p.status()) {
            case CREATED -> Change.to(p, PaymentStatus.PROCESSING);
            case PROCESSING -> Change.none(Applied.ALREADY_APPLIED);
            default -> throw new IllegalStateException("cannot start attempt for payment in " + p.status());
        });
        attempts.insert(attemptId, paymentId, attemptNo, psp);
    }

    @Transactional
    public void attemptDeclined(UUID attemptId, String code, Integer latencyMs) {
        attempts.transition(attemptId, List.of(AttemptStatus.PENDING, AttemptStatus.UNKNOWN), AttemptStatus.DECLINED,
                null, code, latencyMs);
    }

    @Transactional
    public void attemptNotSent(UUID attemptId, String reason) {
        attempts.transition(attemptId, List.of(AttemptStatus.PENDING), AttemptStatus.NOT_SENT, null, reason, null);
    }

    /** The PSP may have charged the customer: park the payment in UNKNOWN; do NOT fail over. */
    @Transactional
    public Applied attemptAmbiguous(UUID attemptId, String reason, Integer latencyMs) {
        PaymentAttempt attempt = attempts.find(attemptId).orElseThrow();
        attempts.transition(attemptId, List.of(AttemptStatus.PENDING), AttemptStatus.UNKNOWN, null, reason, latencyMs);
        return mutate(attempt.paymentId(), p -> switch (p.status()) {
            case PROCESSING -> Change.to(p, PaymentStatus.UNKNOWN).withFailure(reason).event("payment.unknown");
            case UNKNOWN -> Change.none(Applied.ALREADY_APPLIED);
            default -> Change.none(Applied.IGNORED_STALE);
        });
    }

    // ------------------------------------------------------------------ approval / capture

    /**
     * The PSP says this attempt was approved (sync response, webhook, status poll or settlement file).
     * Moves the payment forward and, if captured, records the CAPTURE journal exactly once.
     */
    @Transactional
    public Applied attemptApproved(UUID attemptId, String pspReference, boolean captured, Integer latencyMs) {
        PaymentAttempt attempt = attempts.find(attemptId).orElseThrow();
        if (attempt.status() == AttemptStatus.DECLINED || attempt.status() == AttemptStatus.NOT_SENT) {
            // We already acted on a definitive "no" (and may have failed over). A contradicting "yes"
            // from the PSP must not silently create a second successful charge on this payment.
            log.error("PSP {} approved attempt {} which was recorded as {} — needs review",
                    attempt.psp(), attemptId, attempt.status());
            return Applied.NEEDS_REVIEW;
        }
        AttemptStatus target = captured ? AttemptStatus.CAPTURED : AttemptStatus.AUTHORIZED;
        List<AttemptStatus> from = captured
                ? List.of(AttemptStatus.PENDING, AttemptStatus.UNKNOWN, AttemptStatus.AUTHORIZED)
                : List.of(AttemptStatus.PENDING, AttemptStatus.UNKNOWN);
        attempts.transition(attemptId, from, target, pspReference, null, latencyMs);

        return mutate(attempt.paymentId(), p -> {
            if (p.pspReference() != null && !p.pspReference().equals(pspReference)) {
                // Two different PSP charges for one payment: never auto-resolve money like this.
                log.error("Payment {} already approved by {} but attempt {} reports {} — needs review",
                        p.id(), p.pspReference(), attemptId, pspReference);
                return Change.none(Applied.NEEDS_REVIEW);
            }
            return switch (p.status()) {
                case PROCESSING, UNKNOWN -> {
                    Change c = Change.to(p, PaymentStatus.AUTHORIZED).withPsp(attempt.psp(), pspReference)
                            .withFailure(null).event("payment.authorized");
                    yield captured ? c.thenCapture() : c;
                }
                case AUTHORIZED -> captured ? Change.to(p, PaymentStatus.AUTHORIZED).thenCapture()
                        : Change.none(Applied.ALREADY_APPLIED);
                // A repeated "captured" is a no-op; an "authorized" after capture is a stale event.
                case CAPTURED, PARTIALLY_REFUNDED, REFUNDED ->
                        Change.none(captured ? Applied.ALREADY_APPLIED : Applied.IGNORED_STALE);
                case FAILED -> {
                    // The PSP charged after we gave up on it (e.g. NOT_FOUND then a late success).
                    // Money moved but our payment is FAILED: surface it instead of silently resurrecting.
                    log.error("Late success for FAILED payment {} (attempt {}, psp ref {}) — needs review",
                            p.id(), attemptId, pspReference);
                    yield Change.none(Applied.NEEDS_REVIEW);
                }
                case CREATED -> throw new IllegalStateException("approval for payment that never started: " + p.id());
            };
        });
    }

    /** A previously-unknown attempt is now known to have been declined / never received. */
    @Transactional
    public Applied unknownResolvedAsFailed(UUID attemptId, String code) {
        PaymentAttempt attempt = attempts.find(attemptId).orElseThrow();
        attempts.transition(attemptId, List.of(AttemptStatus.UNKNOWN, AttemptStatus.PENDING), AttemptStatus.DECLINED,
                null, code, null);
        return mutate(attempt.paymentId(), p -> switch (p.status()) {
            case UNKNOWN, PROCESSING -> Change.to(p, PaymentStatus.FAILED).withFailure(code).event("payment.failed");
            default -> Change.none(Applied.IGNORED_STALE);
        });
    }

    @Transactional
    public Applied fail(UUID paymentId, String code) {
        return mutate(paymentId, p -> switch (p.status()) {
            case CREATED, PROCESSING -> Change.to(p, PaymentStatus.FAILED).withFailure(code).event("payment.failed");
            case FAILED -> Change.none(Applied.ALREADY_APPLIED);
            default -> Change.none(Applied.IGNORED_STALE);
        });
    }

    // ------------------------------------------------------------------ refunds

    @Transactional
    public Applied refundSucceeded(UUID refundId, String pspRefundReference) {
        Refund refund = refunds.find(refundId).orElseThrow();
        int changed = refunds.transition(refundId, List.of(Refund.RefundStatus.PENDING, Refund.RefundStatus.UNKNOWN),
                Refund.RefundStatus.SUCCEEDED, pspRefundReference, null);
        if (changed == 0) {
            return Applied.ALREADY_APPLIED;
        }
        Applied applied = mutate(refund.paymentId(), p -> {
            long refunded = p.refundedAmount() + refund.amount();
            PaymentStatus next = refunded >= p.capturedAmount() ? PaymentStatus.REFUNDED : PaymentStatus.PARTIALLY_REFUNDED;
            return Change.to(p, next).withRefunded(refunded);
        });
        Payment p = payments.get(refund.paymentId());
        // Merchant bears the refund; the platform fee is not returned.
        ledger.post(JournalRequest.builder("refund:" + refundId, JournalKind.REFUND)
                .payment(p.id())
                .description("Refund " + refundId)
                .debit(Accounts.merchantPayable(p.merchantId(), p.currency()), refund.amount())
                .credit(Accounts.pspReceivable(p.psp(), p.currency()), refund.amount())
                .build());
        outbox.append("refund", refundId, "refund.succeeded",
                new RefundEvent(refundId, p.id(), p.merchantId(), refund.amount(), "SUCCEEDED", null));
        return applied;
    }

    @Transactional
    public Applied refundFailed(UUID refundId, String code) {
        Refund refund = refunds.find(refundId).orElseThrow();
        int changed = refunds.transition(refundId, List.of(Refund.RefundStatus.PENDING, Refund.RefundStatus.UNKNOWN),
                Refund.RefundStatus.FAILED, null, code);
        if (changed == 0) {
            return Applied.ALREADY_APPLIED;
        }
        Payment p = payments.get(refund.paymentId());
        outbox.append("refund", refundId, "refund.failed",
                new RefundEvent(refundId, p.id(), p.merchantId(), refund.amount(), "FAILED", code));
        return Applied.CHANGED;
    }

    @Transactional
    public void refundAmbiguous(UUID refundId, String reason) {
        refunds.transition(refundId, List.of(Refund.RefundStatus.PENDING), Refund.RefundStatus.UNKNOWN, null, reason);
    }

    // ------------------------------------------------------------------ optimistic-locking engine

    /**
     * Read-decide-write loop. {@code decide} looks at the current row and returns the change to make;
     * the write uses {@code WHERE version = ?}. If another transaction won the race we reload and
     * decide again on fresh data, so the decision is never made on a stale view.
     */
    private Applied mutate(UUID paymentId, Function<Payment, Change> decide) {
        for (int i = 0; i < MAX_CAS_RETRIES; i++) {
            Payment current = payments.get(paymentId);
            Change change = decide.apply(current);
            if (change.result != Applied.CHANGED) {
                return change.result;
            }
            Payment p = current;
            if (!payments.compareAndSet(p, change.status, change.psp, change.pspReference, change.failureCode,
                    p.capturedAmount(), change.refundedAmount)) {
                continue; // lost the race: reload and re-decide
            }
            Payment updated = payments.get(paymentId);
            if (change.event != null) {
                outbox.append("payment", paymentId, change.event, PaymentEvent.of(updated));
            }
            if (change.capture) {
                capture(updated);
            }
            return Applied.CHANGED;
        }
        throw new IllegalStateException("too much contention updating payment " + paymentId);
    }

    private void capture(Payment p) {
        long fee = p.fee();
        ledger.post(JournalRequest.builder("capture:" + p.id(), JournalKind.CAPTURE)
                .payment(p.id())
                .description("Capture via " + p.psp() + " " + p.pspReference())
                .debit(Accounts.pspReceivable(p.psp(), p.currency()), p.amount())
                .credit(Accounts.merchantPayable(p.merchantId(), p.currency()), p.amount() - fee)
                .credit(Accounts.feeRevenue(p.currency()), fee)
                .build());
        if (!payments.compareAndSet(p, PaymentStatus.CAPTURED, p.psp(), p.pspReference(), null, p.amount(),
                p.refundedAmount())) {
            // Same transaction just bumped the version; a concurrent writer would have blocked on our row lock.
            throw new IllegalStateException("lost race while capturing " + p.id());
        }
        outbox.append("payment", p.id(), "payment.captured", PaymentEvent.of(payments.get(p.id())));
    }

    private static final class Change {
        Applied result = Applied.CHANGED;
        PaymentStatus status;
        String psp;
        String pspReference;
        String failureCode;
        long refundedAmount;
        String event;
        boolean capture;

        static Change none(Applied result) {
            Change c = new Change();
            c.result = result;
            return c;
        }

        static Change to(Payment p, PaymentStatus status) {
            Change c = new Change();
            c.status = status;
            c.psp = p.psp();
            c.pspReference = p.pspReference();
            c.failureCode = p.failureCode();
            c.refundedAmount = p.refundedAmount();
            return c;
        }

        Change withPsp(String psp, String ref) {
            this.psp = psp;
            this.pspReference = ref;
            return this;
        }

        Change withFailure(String code) {
            this.failureCode = code;
            return this;
        }

        Change withRefunded(long amount) {
            this.refundedAmount = amount;
            return this;
        }

        Change event(String type) {
            this.event = type;
            return this;
        }

        Change thenCapture() {
            this.capture = true;
            return this;
        }
    }
}
