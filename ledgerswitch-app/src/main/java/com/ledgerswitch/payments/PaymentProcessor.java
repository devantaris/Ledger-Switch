package com.ledgerswitch.payments;

import com.ledgerswitch.common.ApiException;
import com.ledgerswitch.common.Ids;
import com.ledgerswitch.psp.AuthorizeCommand;
import com.ledgerswitch.psp.PspGateway;
import com.ledgerswitch.psp.PspResult;
import com.ledgerswitch.routing.Router;
import com.ledgerswitch.routing.RoutingProperties;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Drives a payment through the PSPs. Deliberately NOT transactional: PSP calls are slow
 * network I/O and must never run while holding DB locks or an open transaction. Each step's
 * outcome is committed through {@link PaymentStateService} before the next step starts.
 */
@Component
public class PaymentProcessor {

    private static final Logger log = LoggerFactory.getLogger(PaymentProcessor.class);

    private final PaymentRepository payments;
    private final AttemptRepository attempts;
    private final PaymentStateService state;
    private final PspGateway gateway;
    private final Router router;
    private final RoutingProperties routing;

    public PaymentProcessor(PaymentRepository payments, AttemptRepository attempts, PaymentStateService state,
                            PspGateway gateway, Router router, RoutingProperties routing) {
        this.payments = payments;
        this.attempts = attempts;
        this.state = state;
        this.gateway = gateway;
        this.router = router;
        this.routing = routing;
    }

    /**
     * Routes the payment, failing over ONLY on definitive outcomes (decline / not sent).
     * Safe to call again for the same payment (e.g. after a crash): it continues where it left off.
     */
    public void process(UUID paymentId) {
        Payment payment = payments.get(paymentId);
        if (payment.status() != PaymentStatus.CREATED && payment.status() != PaymentStatus.PROCESSING) {
            return;
        }
        List<PaymentAttempt> previous = attempts.forPayment(paymentId);

        // Crash recovery: an attempt that was in flight when we died may have charged the customer.
        for (PaymentAttempt a : previous) {
            if (a.status() == AttemptStatus.PENDING) {
                log.warn("Recovering payment {}: attempt {} was in flight, treating as UNKNOWN", paymentId, a.id());
                state.attemptAmbiguous(a.id(), "RECOVERED_IN_FLIGHT", null);
                return;
            }
            if (a.status() == AttemptStatus.UNKNOWN || a.status() == AttemptStatus.AUTHORIZED
                    || a.status() == AttemptStatus.CAPTURED) {
                return; // already being resolved / already succeeded
            }
        }

        Set<String> tried = previous.stream().map(PaymentAttempt::psp).collect(Collectors.toSet());
        int attemptNo = previous.size();
        String lastFailure = previous.isEmpty() ? null : previous.getLast().errorCode();
        boolean automatic = payment.captureMode() == CaptureMode.AUTOMATIC;

        for (String psp : router.rank(tried)) {
            if (attemptNo >= routing.maxAttempts()) {
                break;
            }
            attemptNo++;
            UUID attemptId = Ids.newId();
            state.startAttempt(paymentId, attemptId, attemptNo, psp);
            router.recordDecision(psp);

            long start = System.nanoTime();
            PspResult result = gateway.authorize(psp,
                    new AuthorizeCommand(attemptId, payment.amount(), payment.currency(), automatic));
            int latencyMs = (int) ((System.nanoTime() - start) / 1_000_000);

            switch (result) {
                case PspResult.Approved a -> {
                    state.attemptApproved(attemptId, a.pspReference(), a.status() == PspResult.ChargeStatus.CAPTURED,
                            latencyMs);
                    if (automatic && a.status() == PspResult.ChargeStatus.AUTHORIZED) {
                        tryCapture(paymentId);
                    }
                    return;
                }
                case PspResult.Declined d -> {
                    state.attemptDeclined(attemptId, d.code(), latencyMs);
                    lastFailure = d.code();
                    if (routing.nonRetryableDeclineCodes().contains(d.code())) {
                        // The card itself is the problem; another PSP would decline too.
                        state.fail(paymentId, d.code());
                        return;
                    }
                }
                case PspResult.NotSent n -> {
                    state.attemptNotSent(attemptId, n.reason());
                    lastFailure = n.reason();
                }
                case PspResult.Ambiguous a -> {
                    // The customer may have been charged. Failing over now could charge them twice.
                    state.attemptAmbiguous(attemptId, a.reason(), latencyMs);
                    return;
                }
            }
        }
        state.fail(paymentId, lastFailure == null ? "NO_PSP_AVAILABLE" : lastFailure);
    }

    /** Captures an AUTHORIZED payment at its PSP. PSP capture is idempotent per charge, so retrying is safe. */
    public Payment capture(UUID paymentId) {
        Payment p = payments.get(paymentId);
        if (p.status().isCaptured()) {
            return p;
        }
        if (p.status() != PaymentStatus.AUTHORIZED) {
            throw ApiException.conflict("invalid_state", "Payment in status " + p.status() + " cannot be captured");
        }
        PaymentAttempt attempt = approvedAttempt(p);
        PspResult result = gateway.capture(p.psp(), p.pspReference(), p.amount());
        switch (result) {
            case PspResult.Approved a -> state.attemptApproved(attempt.id(), p.pspReference(), true, null);
            case PspResult.Declined d -> throw ApiException.unprocessable("capture_declined",
                    "PSP declined the capture: " + d.code());
            case PspResult.NotSent n -> throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "capture_pending",
                    "PSP unavailable, payment remains AUTHORIZED; retry the capture");
            case PspResult.Ambiguous a -> throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "capture_pending",
                    "Capture outcome unknown, payment remains AUTHORIZED; retrying is safe");
        }
        return payments.get(paymentId);
    }

    private void tryCapture(UUID paymentId) {
        try {
            capture(paymentId);
        } catch (ApiException e) {
            log.warn("Auto-capture of {} did not complete: {}", paymentId, e.getMessage());
        }
    }

    private PaymentAttempt approvedAttempt(Payment p) {
        return attempts.forPayment(p.id()).stream()
                .filter(a -> p.pspReference() != null && p.pspReference().equals(a.pspReference()))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("no approved attempt for " + p.id()));
    }
}
