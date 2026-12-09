package com.ledgerswitch.psp;

public record SettlementRow(String pspReference, String merchantReference, String type, long amount, String currency) {
}
