package com.ledgerswitch.payments;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

public final class PaymentDtos {

    private PaymentDtos() {
    }

    /** @param amount in minor units (paise) */
    public record CreatePaymentRequest(
            @NotNull @Positive @Max(1_000_000_000_000L) Long amount,
            @NotNull @Pattern(regexp = "[A-Z]{3}") String currency,
            CaptureMode captureMode,
            @Size(max = 128) String merchantReference) {

        public CaptureMode captureModeOrDefault() {
            return captureMode == null ? CaptureMode.AUTOMATIC : captureMode;
        }
    }

    public record RefundRequest(@NotNull @Positive Long amount, @Size(max = 256) String reason) {
    }

    public record AttemptView(UUID id, int attemptNo, String psp, String pspReference, String status,
                              Integer latencyMs, String errorCode, Integer pollCount, OffsetDateTime nextPollAt,
                              OffsetDateTime createdAt) {
        static AttemptView of(PaymentAttempt a) {
            boolean polled = a.status() == AttemptStatus.UNKNOWN || a.pollCount() > 0;
            return new AttemptView(a.id(), a.attemptNo(), a.psp(), a.pspReference(), a.status().name(), a.latencyMs(),
                    a.errorCode(), polled ? a.pollCount() : null, a.nextPollAt(), a.createdAt());
        }
    }

    public record PaymentView(UUID id, UUID merchantId, String merchantReference, long amount, String currency,
                              String status, String captureMode, long capturedAmount, long refundedAmount,
                              long feeAmount, String psp, String pspReference, String failureCode,
                              OffsetDateTime createdAt, OffsetDateTime updatedAt, List<AttemptView> attempts) {

        public static PaymentView of(Payment p, List<PaymentAttempt> attempts) {
            return new PaymentView(p.id(), p.merchantId(), p.merchantReference(), p.amount(), p.currency(),
                    p.status().name(), p.captureMode().name(), p.capturedAmount(), p.refundedAmount(),
                    p.status().isCaptured() ? p.fee() : 0, p.psp(), p.pspReference(), p.failureCode(),
                    p.createdAt(), p.updatedAt(),
                    attempts == null ? null : attempts.stream().map(AttemptView::of).toList());
        }
    }

    public record RefundView(UUID id, UUID paymentId, long amount, String status, String reason, String errorCode,
                             OffsetDateTime createdAt) {
        public static RefundView of(Refund r) {
            return new RefundView(r.id(), r.paymentId(), r.amount(), r.status().name(), r.reason(), r.errorCode(),
                    r.createdAt());
        }
    }
}
