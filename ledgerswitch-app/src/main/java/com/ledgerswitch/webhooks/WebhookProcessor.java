package com.ledgerswitch.webhooks;

import com.ledgerswitch.payments.AttemptRepository;
import com.ledgerswitch.payments.AttemptStatus;
import com.ledgerswitch.payments.PaymentAttempt;
import com.ledgerswitch.payments.PaymentStateService;
import com.ledgerswitch.payments.PaymentStateService.Applied;
import com.ledgerswitch.payments.RefundRepository;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Applies PSP webhooks. The inbox insert (dedup on psp + event id) and the state change commit in
 * ONE transaction: if applying fails we return 5xx, nothing is recorded, and the PSP's retry is
 * processed normally. Events that would move a payment backwards are ignored.
 */
@Service
public class WebhookProcessor {

    private static final Logger log = LoggerFactory.getLogger(WebhookProcessor.class);

    private final JdbcClient jdbc;
    private final AttemptRepository attempts;
    private final RefundRepository refunds;
    private final PaymentStateService state;
    private final MeterRegistry meters;

    public WebhookProcessor(JdbcClient jdbc, AttemptRepository attempts, RefundRepository refunds,
                            PaymentStateService state, MeterRegistry meters) {
        this.jdbc = jdbc;
        this.attempts = attempts;
        this.refunds = refunds;
        this.state = state;
        this.meters = meters;
    }

    @Transactional
    public String handle(String psp, PspWebhookEvent event, String rawBody) {
        int inserted = jdbc.sql("""
                INSERT INTO webhook_inbox (psp, event_id, event_type, psp_reference, payload)
                VALUES (:psp, :id, :type, :ref, CAST(:payload AS jsonb))
                ON CONFLICT (psp, event_id) DO NOTHING
                """)
                .param("psp", psp).param("id", event.eventId()).param("type", event.type())
                .param("ref", event.pspReference()).param("payload", rawBody)
                .update();
        String outcome = inserted == 0 ? "DUPLICATE" : apply(psp, event);
        if (inserted == 1) {
            jdbc.sql("UPDATE webhook_inbox SET outcome = :o WHERE psp = :psp AND event_id = :id")
                    .param("o", outcome).param("psp", psp).param("id", event.eventId()).update();
        }
        meters.counter("ledgerswitch.webhooks", "psp", psp, "type", String.valueOf(event.type()), "outcome", outcome)
                .increment();
        log.debug("Webhook {} {} from {} -> {}", event.eventId(), event.type(), psp, outcome);
        return outcome;
    }

    private String apply(String psp, PspWebhookEvent e) {
        String type = e.type() == null ? "" : e.type();
        if (type.startsWith("refund.")) {
            return applyRefund(e, type);
        }
        Optional<PaymentAttempt> found = parseUuid(e.merchantReference()).flatMap(attempts::find)
                .or(() -> e.pspReference() == null ? Optional.empty() : attempts.findByPspReference(e.pspReference()));
        if (found.isEmpty()) {
            return "UNKNOWN_ATTEMPT";
        }
        PaymentAttempt attempt = found.get();
        if (!attempt.psp().equals(psp)) {
            log.warn("Webhook from {} for attempt {} routed to {}", psp, attempt.id(), attempt.psp());
            return "WRONG_PSP";
        }
        Applied applied = switch (type) {
            case "charge.authorized" -> state.attemptApproved(attempt.id(), e.pspReference(), false, null);
            case "charge.captured" -> state.attemptApproved(attempt.id(), e.pspReference(), true, null);
            case "charge.declined" -> {
                // Only resolve attempts we are waiting on. While the synchronous call is still in flight
                // (PENDING) the request thread owns the decision, including whether to fail over.
                if (attempt.status() == AttemptStatus.UNKNOWN) {
                    yield state.unknownResolvedAsFailed(attempt.id(),
                            e.declineCode() == null ? "DECLINED" : e.declineCode());
                }
                yield Applied.ALREADY_APPLIED;
            }
            default -> null;
        };
        return applied == null ? "UNSUPPORTED_TYPE" : applied.name();
    }

    private String applyRefund(PspWebhookEvent e, String type) {
        Optional<UUID> refundId = parseUuid(e.refundReference()).filter(id -> refunds.find(id).isPresent());
        if (refundId.isEmpty()) {
            return "UNKNOWN_REFUND";
        }
        Applied applied = switch (type) {
            case "refund.succeeded" -> state.refundSucceeded(refundId.get(), null);
            case "refund.failed" -> state.refundFailed(refundId.get(), e.declineCode());
            default -> null;
        };
        return applied == null ? "UNSUPPORTED_TYPE" : applied.name();
    }

    private static Optional<UUID> parseUuid(String s) {
        try {
            return s == null ? Optional.empty() : Optional.of(UUID.fromString(s));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}
