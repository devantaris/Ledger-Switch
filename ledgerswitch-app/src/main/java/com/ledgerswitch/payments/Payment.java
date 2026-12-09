package com.ledgerswitch.payments;

import java.time.OffsetDateTime;
import java.util.UUID;

public record Payment(
        UUID id,
        UUID merchantId,
        String merchantReference,
        long amount,
        String currency,
        PaymentStatus status,
        CaptureMode captureMode,
        int feeBps,
        long capturedAmount,
        long refundedAmount,
        String psp,
        String pspReference,
        String failureCode,
        int version,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt,
        OffsetDateTime capturedAt) {

    /** Platform fee, rounded half-up, in minor units. */
    public long fee() {
        return (amount * feeBps + 5_000) / 10_000;
    }

    public long refundable() {
        return capturedAmount - refundedAmount;
    }
}
