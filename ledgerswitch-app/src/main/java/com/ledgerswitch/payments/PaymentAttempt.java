package com.ledgerswitch.payments;

import java.time.OffsetDateTime;
import java.util.UUID;

public record PaymentAttempt(
        UUID id,
        UUID paymentId,
        int attemptNo,
        String psp,
        String pspReference,
        AttemptStatus status,
        Integer latencyMs,
        String errorCode,
        int pollCount,
        OffsetDateTime nextPollAt,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt) {
}
