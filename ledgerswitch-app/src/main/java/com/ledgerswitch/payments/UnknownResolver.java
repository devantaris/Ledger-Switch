package com.ledgerswitch.payments;

import com.ledgerswitch.psp.PspGateway;
import com.ledgerswitch.psp.PspLookup;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Resolves payments (and refunds) stuck in UNKNOWN by asking the PSP what actually happened.
 * Webhooks usually get there first; this poller is the safety net for lost webhooks.
 */
@Component
public class UnknownResolver {

    private static final Logger log = LoggerFactory.getLogger(UnknownResolver.class);
    private static final Duration LEASE = Duration.ofSeconds(30);
    private static final Duration MAX_BACKOFF = Duration.ofMinutes(10);

    private final AttemptRepository attempts;
    private final RefundRepository refunds;
    private final PaymentRepository payments;
    private final PaymentStateService state;
    private final PaymentProcessor processor;
    private final PspGateway gateway;
    private final ResolverProperties props;

    public UnknownResolver(AttemptRepository attempts, RefundRepository refunds, PaymentRepository payments,
                           PaymentStateService state, PaymentProcessor processor, PspGateway gateway,
                           ResolverProperties props) {
        this.attempts = attempts;
        this.refunds = refunds;
        this.payments = payments;
        this.state = state;
        this.processor = processor;
        this.gateway = gateway;
        this.props = props;
    }

    @Scheduled(fixedDelayString = "${ledgerswitch.resolver.interval:2s}",
            initialDelayString = "${ledgerswitch.resolver.initial-delay:3s}")
    public void scheduled() {
        if (props.enabled()) {
            resolveDue();
        }
    }

    /** @return number of items examined */
    public int resolveDue() {
        List<PaymentAttempt> due = attempts.leaseDueUnknown(50, LEASE);
        due.forEach(this::resolveAttempt);
        List<Refund> dueRefunds = refunds.leaseDueUnknown(50, LEASE);
        dueRefunds.forEach(this::resolveRefund);
        List<UUID> stuck = payments.stuckAutoCapture(props.firstPollDelay(), 50);
        stuck.forEach(this::completeAutoCapture);
        return due.size() + dueRefunds.size() + stuck.size();
    }

    /**
     * Finishes an AUTOMATIC-capture payment left in AUTHORIZED. PSP capture is idempotent per charge,
     * so this is safe even if the PSP already captured (it just confirms it).
     */
    public void completeAutoCapture(UUID paymentId) {
        Payment p = payments.get(paymentId);
        if (p.captureMode() != CaptureMode.AUTOMATIC || p.status() != PaymentStatus.AUTHORIZED) {
            return;
        }
        try {
            processor.capture(paymentId);
            log.info("Completed auto-capture of {}", paymentId);
        } catch (RuntimeException e) {
            log.warn("Auto-capture of {} still pending: {}", paymentId, e.getMessage());
        }
    }

    public void resolveAttempt(PaymentAttempt a) {
        PspLookup lookup = gateway.lookupCharge(a.psp(), a.id());
        switch (lookup) {
            case PspLookup.Found f -> {
                switch (f.status()) {
                    case "CAPTURED" -> state.attemptApproved(a.id(), f.pspReference(), true, null);
                    case "AUTHORIZED" -> {
                        state.attemptApproved(a.id(), f.pspReference(), false, null);
                        completeAutoCapture(a.paymentId());
                    }
                    default -> state.unknownResolvedAsFailed(a.id(),
                            f.declineCode() != null ? f.declineCode() : f.status());
                }
                log.info("Resolved UNKNOWN attempt {} via status poll: {}", a.id(), f.status());
            }
            case PspLookup.NotFound nf -> {
                boolean graceOver = a.createdAt().plus(props.notFoundGrace()).isBefore(OffsetDateTime.now());
                if (graceOver) {
                    state.unknownResolvedAsFailed(a.id(), "NOT_RECEIVED_BY_PSP");
                    log.info("Attempt {} never reached {}: payment failed safely", a.id(), a.psp());
                } else {
                    attempts.scheduleNextPoll(a.id(), backoff(a.pollCount()), null);
                }
            }
            case PspLookup.Unavailable u -> {
                if (a.pollCount() >= props.maxPolls()) {
                    log.error("Attempt {} still UNKNOWN after {} polls — manual review", a.id(), a.pollCount());
                    attempts.scheduleNextPoll(a.id(), Duration.ofHours(1), "MANUAL_REVIEW");
                } else {
                    attempts.scheduleNextPoll(a.id(), backoff(a.pollCount()), null);
                }
            }
        }
    }

    public void resolveRefund(Refund r) {
        Payment p = payments.get(r.paymentId());
        PspLookup lookup = gateway.lookupRefund(p.psp(), r.id());
        switch (lookup) {
            case PspLookup.Found f when "SUCCEEDED".equals(f.status()) -> state.refundSucceeded(r.id(), f.pspReference());
            case PspLookup.Found f -> state.refundFailed(r.id(), f.declineCode() != null ? f.declineCode() : f.status());
            case PspLookup.NotFound nf -> {
                if (r.createdAt().plus(props.notFoundGrace()).isBefore(OffsetDateTime.now())) {
                    state.refundFailed(r.id(), "NOT_RECEIVED_BY_PSP");
                }
            }
            case PspLookup.Unavailable u -> {
                // leased next_poll_at already pushes the next try out
            }
        }
    }

    static Duration backoff(int pollCount) {
        long secs = (long) Math.min(MAX_BACKOFF.toSeconds(), 2 * Math.pow(2, Math.min(pollCount, 10)));
        return Duration.ofSeconds(secs);
    }
}
