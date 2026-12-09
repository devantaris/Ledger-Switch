package com.ledgerswitch.psp;

/**
 * Outcome of a state-changing call to a PSP. The split between {@link NotSent} and
 * {@link Ambiguous} is the most important distinction in the whole switch:
 * <ul>
 *   <li>{@link Declined} / {@link NotSent}: the PSP definitely did not move money, so failing over is safe.</li>
 *   <li>{@link Ambiguous}: the request may have been processed (timeout, 5xx, connection reset after send).
 *       Failing over could charge the customer twice, so we must find out the truth first.</li>
 * </ul>
 */
public sealed interface PspResult {

    record Approved(String pspReference, ChargeStatus status) implements PspResult {
    }

    record Declined(String code, String pspReference) implements PspResult {
    }

    record NotSent(String reason) implements PspResult {
    }

    record Ambiguous(String reason) implements PspResult {
    }

    enum ChargeStatus {
        AUTHORIZED, CAPTURED, SUCCEEDED
    }
}
