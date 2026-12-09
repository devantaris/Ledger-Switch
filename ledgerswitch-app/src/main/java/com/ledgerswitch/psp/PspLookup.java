package com.ledgerswitch.psp;

/** Result of asking a PSP "what happened to this request?". */
public sealed interface PspLookup {

    /** @param status PSP-side status, e.g. AUTHORIZED, CAPTURED, DECLINED, SUCCEEDED, FAILED */
    record Found(String pspReference, String status, long amount, String declineCode) implements PspLookup {
    }

    record NotFound() implements PspLookup {
    }

    record Unavailable(String reason) implements PspLookup {
    }
}
