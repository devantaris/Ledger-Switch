package com.ledgerswitch.ledger;

import java.util.UUID;

/**
 * Chart of accounts. Codes are deterministic, so any module can name an account
 * without looking it up first; {@link LedgerService} creates accounts on first use.
 * Every account holds exactly one currency, so the currency is part of the code
 * ({@code PSP_A_RECEIVABLE_INR}, {@code PSP_A_RECEIVABLE_USD}): an INR and a USD
 * receivable are different accounts, never one account with mixed postings.
 */
public final class Accounts {

    private Accounts() {
    }

    /** Money a PSP has collected from customers and owes us (asset). */
    public static AccountRef pspReceivable(String psp, String currency) {
        return of(psp + "_RECEIVABLE", AccountType.ASSET, currency);
    }

    /** Money we owe a merchant (liability). */
    public static AccountRef merchantPayable(UUID merchantId, String currency) {
        return of("MERCHANT_" + merchantId + "_PAYABLE", AccountType.LIABILITY, currency);
    }

    public static AccountRef feeRevenue(String currency) {
        return of("PLATFORM_FEE_REVENUE", AccountType.REVENUE, currency);
    }

    public static AccountRef bankCash(String currency) {
        return of("BANK_CASH", AccountType.ASSET, currency);
    }

    private static AccountRef of(String base, AccountType type, String currency) {
        return new AccountRef(base + "_" + currency, type, currency);
    }

    public record AccountRef(String code, AccountType type, String currency) {
    }
}
