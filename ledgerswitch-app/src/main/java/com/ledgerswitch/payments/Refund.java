package com.ledgerswitch.payments;

import java.time.OffsetDateTime;
import java.util.UUID;

public record Refund(
        UUID id,
        UUID paymentId,
        long amount,
        RefundStatus status,
        String reason,
        String pspRefundReference,
        String errorCode,
        int pollCount,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt) {

    public enum RefundStatus {
        PENDING, SUCCEEDED, FAILED, UNKNOWN
    }
}
