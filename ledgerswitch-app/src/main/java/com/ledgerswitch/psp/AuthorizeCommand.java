package com.ledgerswitch.psp;

import java.util.UUID;

/** @param merchantReference our attempt id; the PSP deduplicates on it, so resending is safe */
public record AuthorizeCommand(UUID merchantReference, long amount, String currency, boolean capture) {
}
