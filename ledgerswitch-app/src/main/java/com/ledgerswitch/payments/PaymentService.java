package com.ledgerswitch.payments;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ledgerswitch.common.ApiException;
import com.ledgerswitch.common.Ids;
import com.ledgerswitch.idempotency.IdempotencyService;
import com.ledgerswitch.idempotency.IdempotencyService.Begin;
import com.ledgerswitch.payments.PaymentDtos.CreatePaymentRequest;
import com.ledgerswitch.payments.PaymentDtos.PaymentView;
import com.ledgerswitch.payments.PaymentDtos.RefundRequest;
import com.ledgerswitch.payments.PaymentDtos.RefundView;
import com.ledgerswitch.psp.PspGateway;
import com.ledgerswitch.psp.PspResult;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/** Merchant-facing use cases. Wraps every state-changing call in an idempotency key. */
@Service
public class PaymentService {

    /** A response plus whether it was replayed from a previous identical request. */
    public record ApiResponse(int status, String body, boolean replayed) {
    }

    private final IdempotencyService idempotency;
    private final PaymentStateService state;
    private final PaymentProcessor processor;
    private final PaymentRepository payments;
    private final AttemptRepository attempts;
    private final RefundRepository refunds;
    private final MerchantRepository merchants;
    private final PspGateway gateway;
    private final ObjectMapper json;

    public PaymentService(IdempotencyService idempotency, PaymentStateService state, PaymentProcessor processor,
                          PaymentRepository payments, AttemptRepository attempts, RefundRepository refunds,
                          MerchantRepository merchants, PspGateway gateway, ObjectMapper json) {
        this.idempotency = idempotency;
        this.state = state;
        this.processor = processor;
        this.payments = payments;
        this.attempts = attempts;
        this.refunds = refunds;
        this.merchants = merchants;
        this.gateway = gateway;
        this.json = json;
    }

    // ------------------------------------------------------------------ payments

    public ApiResponse create(UUID merchantId, String idempotencyKey, CreatePaymentRequest req) {
        MerchantRepository.Merchant merchant = merchant(merchantId);
        String hash = IdempotencyService.hash("POST /v1/payments", String.valueOf(req.amount()), req.currency(),
                req.captureModeOrDefault().name(), req.merchantReference());

        Begin begin = idempotency.begin(merchantId, idempotencyKey, hash, () -> {
            UUID id = Ids.newId();
            state.createPayment(id, merchantId, req.merchantReference(), req.amount(), req.currency(),
                    req.captureModeOrDefault(), merchant.feeBps());
            return id;
        });

        return switch (begin) {
            case Begin.Replay r -> new ApiResponse(r.status(), r.body(), true);
            case Begin.Started s -> finishPayment(merchantId, idempotencyKey, hash, s.resourceId());
            case Begin.Resumed r -> finishPayment(merchantId, idempotencyKey, hash, r.resourceId());
        };
    }

    private ApiResponse finishPayment(UUID merchantId, String key, String hash, UUID paymentId) {
        processor.process(paymentId);
        Payment p = payments.get(paymentId);
        int status = switch (p.status()) {
            case UNKNOWN, PROCESSING, CREATED -> HttpStatus.ACCEPTED.value();
            default -> HttpStatus.CREATED.value();
        };
        String body = write(PaymentView.of(p, attempts.forPayment(paymentId)));
        idempotency.complete(merchantId, key, hash, status, body);
        return new ApiResponse(status, body, false);
    }

    public PaymentView get(UUID merchantId, UUID paymentId) {
        Payment p = owned(merchantId, paymentId);
        return PaymentView.of(p, attempts.forPayment(paymentId));
    }

    /** Capture is naturally idempotent (capturing a captured payment returns it), so no key is required. */
    public PaymentView capture(UUID merchantId, UUID paymentId) {
        owned(merchantId, paymentId);
        Payment p = processor.capture(paymentId);
        return PaymentView.of(p, attempts.forPayment(paymentId));
    }

    // ------------------------------------------------------------------ refunds

    public ApiResponse refund(UUID merchantId, UUID paymentId, String idempotencyKey, RefundRequest req) {
        merchant(merchantId);
        String hash = IdempotencyService.hash("POST /v1/payments/refunds", paymentId.toString(),
                String.valueOf(req.amount()), req.reason());

        Begin begin = idempotency.begin(merchantId, idempotencyKey, hash, () -> {
            // Row lock serialises concurrent refunds of the same payment so they cannot over-refund.
            Payment p = payments.findForUpdate(paymentId)
                    .filter(x -> x.merchantId().equals(merchantId))
                    .orElseThrow(() -> ApiException.notFound("payment"));
            if (!p.status().isCaptured()) {
                throw ApiException.conflict("invalid_state", "Payment in status " + p.status() + " cannot be refunded");
            }
            long available = p.capturedAmount() - refunds.reservedAmount(paymentId);
            if (req.amount() > available) {
                throw ApiException.unprocessable("refund_exceeds_available",
                        "Refund of " + req.amount() + " exceeds refundable amount " + available);
            }
            UUID refundId = Ids.newId();
            refunds.insert(refundId, paymentId, req.amount(), req.reason());
            return refundId;
        });

        return switch (begin) {
            case Begin.Replay r -> new ApiResponse(r.status(), r.body(), true);
            case Begin.Started s -> finishRefund(merchantId, idempotencyKey, hash, s.resourceId());
            case Begin.Resumed r -> finishRefund(merchantId, idempotencyKey, hash, r.resourceId());
        };
    }

    private ApiResponse finishRefund(UUID merchantId, String key, String hash, UUID refundId) {
        executeRefund(refundId);
        Refund r = refunds.find(refundId).orElseThrow();
        int status = r.status() == Refund.RefundStatus.UNKNOWN || r.status() == Refund.RefundStatus.PENDING
                ? HttpStatus.ACCEPTED.value() : HttpStatus.CREATED.value();
        String body = write(RefundView.of(r));
        idempotency.complete(merchantId, key, hash, status, body);
        return new ApiResponse(status, body, false);
    }

    /**
     * Sends the refund to the PSP. The refund id is the PSP-side idempotency key, so re-sending
     * after a crash or an ambiguous response can never refund twice.
     */
    public void executeRefund(UUID refundId) {
        Refund refund = refunds.find(refundId).orElseThrow();
        if (refund.status() != Refund.RefundStatus.PENDING) {
            return;
        }
        Payment p = payments.get(refund.paymentId());
        PspResult result = gateway.refund(p.psp(), p.pspReference(), refundId, refund.amount());
        switch (result) {
            case PspResult.Approved a -> state.refundSucceeded(refundId, a.pspReference());
            case PspResult.Declined d -> state.refundFailed(refundId, d.code());
            case PspResult.NotSent n -> state.refundFailed(refundId, n.reason());
            case PspResult.Ambiguous a -> state.refundAmbiguous(refundId, a.reason());
        }
    }

    public java.util.List<RefundView> refunds(UUID merchantId, UUID paymentId) {
        owned(merchantId, paymentId);
        return refunds.forPayment(paymentId).stream().map(RefundView::of).toList();
    }

    // ------------------------------------------------------------------ helpers

    private MerchantRepository.Merchant merchant(UUID merchantId) {
        return merchants.find(merchantId).orElseThrow(() ->
                new ApiException(HttpStatus.UNAUTHORIZED, "unknown_merchant", "Unknown merchant"));
    }

    private Payment owned(UUID merchantId, UUID paymentId) {
        return payments.find(paymentId)
                .filter(p -> p.merchantId().equals(merchantId))
                .orElseThrow(() -> ApiException.notFound("payment"));
    }

    private String write(Object o) {
        try {
            return json.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
