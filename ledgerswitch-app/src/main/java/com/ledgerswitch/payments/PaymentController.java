package com.ledgerswitch.payments;

import com.ledgerswitch.payments.PaymentDtos.CreatePaymentRequest;
import com.ledgerswitch.payments.PaymentDtos.PaymentView;
import com.ledgerswitch.payments.PaymentDtos.RefundRequest;
import com.ledgerswitch.payments.PaymentDtos.RefundView;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Merchant API. The merchant is identified by the {@code X-Merchant-Id} header (a stand-in for
 * API-key authentication, which is out of scope for this project).
 */
@RestController
@RequestMapping("/v1/payments")
public class PaymentController {

    static final String MERCHANT = "X-Merchant-Id";
    static final String IDEMPOTENCY_KEY = "Idempotency-Key";

    private final PaymentService service;

    public PaymentController(PaymentService service) {
        this.service = service;
    }

    @PostMapping
    public ResponseEntity<String> create(@RequestHeader(MERCHANT) UUID merchantId,
                                         @RequestHeader(IDEMPOTENCY_KEY) String key,
                                         @Valid @RequestBody CreatePaymentRequest request) {
        return toResponse(service.create(merchantId, key, request));
    }

    @GetMapping("/{id}")
    public PaymentView get(@RequestHeader(MERCHANT) UUID merchantId, @PathVariable UUID id) {
        return service.get(merchantId, id);
    }

    @PostMapping("/{id}/capture")
    public PaymentView capture(@RequestHeader(MERCHANT) UUID merchantId, @PathVariable UUID id) {
        return service.capture(merchantId, id);
    }

    @PostMapping("/{id}/refunds")
    public ResponseEntity<String> refund(@RequestHeader(MERCHANT) UUID merchantId,
                                         @RequestHeader(IDEMPOTENCY_KEY) String key,
                                         @PathVariable UUID id,
                                         @Valid @RequestBody RefundRequest request) {
        return toResponse(service.refund(merchantId, id, key, request));
    }

    @GetMapping("/{id}/refunds")
    public List<RefundView> refunds(@RequestHeader(MERCHANT) UUID merchantId, @PathVariable UUID id) {
        return service.refunds(merchantId, id);
    }

    private static ResponseEntity<String> toResponse(PaymentService.ApiResponse r) {
        ResponseEntity.BodyBuilder b = ResponseEntity.status(r.status()).contentType(MediaType.APPLICATION_JSON);
        if (r.replayed()) {
            b.header("Idempotent-Replayed", "true");
        }
        return b.body(r.body());
    }
}
