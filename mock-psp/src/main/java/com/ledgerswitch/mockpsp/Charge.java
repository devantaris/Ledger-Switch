package com.ledgerswitch.mockpsp;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Mutable charge record held in memory by the mock PSP. Guarded by synchronizing on the instance. */
public final class Charge {

    final String psp;
    final String pspReference;
    final String merchantReference;
    final long amount;
    final String currency;
    final Instant createdAt;
    volatile String status;          // AUTHORIZED, CAPTURED, DECLINED
    volatile String declineCode;
    volatile Instant capturedAt;
    volatile long refundedAmount;
    final List<RefundRecord> refunds = new CopyOnWriteArrayList<>();

    Charge(String psp, String pspReference, String merchantReference, long amount, String currency, String status,
           String declineCode) {
        this.psp = psp;
        this.pspReference = pspReference;
        this.merchantReference = merchantReference;
        this.amount = amount;
        this.currency = currency;
        this.status = status;
        this.declineCode = declineCode;
        this.createdAt = Instant.now();
        if ("CAPTURED".equals(status)) {
            this.capturedAt = createdAt;
        }
    }

    public record RefundRecord(String refundReference, String pspRefundReference, long amount, String status,
                               String declineCode, Instant createdAt) {
    }

    public record View(String pspReference, String merchantReference, String status, long amount, String currency,
                       String declineCode, long refundedAmount, Instant createdAt, Instant capturedAt) {
    }

    View view() {
        return new View(pspReference, merchantReference, status, amount, currency, declineCode, refundedAmount,
                createdAt, capturedAt);
    }
}
