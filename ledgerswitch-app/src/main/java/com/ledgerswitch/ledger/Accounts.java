package com.ledgerswitch.ledger;

import java.util.UUID;

/**
 * Chart of accounts. Codes are deterministic, so any module can name an account
 * without looking it up first; {@link LedgerService} creates accounts on first use.
 */
public final class Accounts {

    public static final String PLATFORM_FEE_REVENUE = "PLATFORM_FEE_REVENUE";
    public static final String BANK_CASH = "BANK_CASH";

    private Accounts() {
    }

    /** Money a PSP has collected from customers and owes us (asset). */
    public static AccountRef pspReceivable(String psp, String currency) {
        return new AccountRef(psp + "_RECEIVABLE", AccountType.ASSET, currency);
    }

    /** Money we owe a merchant (liability). */
    public static AccountRef merchantPayable(UUID merchantId, String currency) {
        return new AccountRef("MERCHANT_" + merchantId + "_PAYABLE", AccountType.LIABILITY, currency);
    }

    public static AccountRef feeRevenue(String currency) {
        return new AccountRef(PLATFORM_FEE_REVENUE, AccountType.REVENUE, currency);
    }

    public static AccountRef bankCash(String currency) {
        return new AccountRef(BANK_CASH, AccountType.ASSET, currency);
    }

    public record AccountRef(String code, AccountType type, String currency) {
    }
}
