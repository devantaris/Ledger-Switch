package com.ledgerswitch.psp;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** Transport-level access to a PSP. Implementations must never throw for PSP/network failures. */
public interface PspClient {

    PspResult authorize(String psp, AuthorizeCommand command);

    PspResult capture(String psp, String pspReference, long amount);

    PspLookup lookupCharge(String psp, UUID merchantReference);

    PspResult refund(String psp, String pspReference, UUID refundId, long amount);

    PspLookup lookupRefund(String psp, UUID refundId);

    List<SettlementRow> settlement(String psp, LocalDate date);
}
