package com.ledgerswitch.payments;

public enum AttemptStatus {
    /** Row committed, PSP call in flight. If we crash here the outcome is unknown. */
    PENDING,
    AUTHORIZED,
    CAPTURED,
    DECLINED,
    /** Timed out / 5xx: the PSP may have charged. Resolved by status polling or webhook. */
    UNKNOWN,
    /** Never reached the PSP (connection refused, circuit open). Safe to fail over. */
    NOT_SENT
}
