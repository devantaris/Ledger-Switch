package com.ledgerswitch.payments;

import java.util.EnumSet;
import java.util.Set;

/**
 * <pre>
 * CREATED -> PROCESSING -> AUTHORIZED -> CAPTURED -> PARTIALLY_REFUNDED -> REFUNDED
 *                 |            ^
 *                 |            | status poll / webhook
 *                 +-> UNKNOWN -+-> FAILED
 *                 +-> FAILED
 * </pre>
 * {@code rank} orders states along the happy path so stale events (e.g. a late
 * AUTHORIZED webhook after CAPTURED) are recognised and ignored.
 */
public enum PaymentStatus {
    CREATED(0),
    PROCESSING(1),
    UNKNOWN(2),
    AUTHORIZED(3),
    CAPTURED(4),
    PARTIALLY_REFUNDED(5),
    REFUNDED(6),
    FAILED(9);

    private final int rank;

    PaymentStatus(int rank) {
        this.rank = rank;
    }

    public int rank() {
        return rank;
    }

    public Set<PaymentStatus> next() {
        return switch (this) {
            case CREATED -> EnumSet.of(PROCESSING, FAILED);
            case PROCESSING -> EnumSet.of(AUTHORIZED, UNKNOWN, FAILED);
            case UNKNOWN -> EnumSet.of(AUTHORIZED, FAILED);
            case AUTHORIZED -> EnumSet.of(CAPTURED, FAILED);
            case CAPTURED -> EnumSet.of(PARTIALLY_REFUNDED, REFUNDED);
            case PARTIALLY_REFUNDED -> EnumSet.of(PARTIALLY_REFUNDED, REFUNDED);
            case REFUNDED, FAILED -> EnumSet.noneOf(PaymentStatus.class);
        };
    }

    public boolean canTransitionTo(PaymentStatus target) {
        return next().contains(target);
    }

    public boolean isCaptured() {
        return this == CAPTURED || this == PARTIALLY_REFUNDED || this == REFUNDED;
    }

    public boolean isTerminal() {
        return this == REFUNDED || this == FAILED;
    }
}
