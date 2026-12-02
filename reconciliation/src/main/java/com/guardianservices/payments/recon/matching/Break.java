package com.guardianservices.payments.recon.matching;

/** An exception found by the matcher; amounts are null on the side where the payment is absent. */
public record Break(String endToEndId, BreakType type, Long ledgerAmountMinor, Long settlementAmountMinor,
                    String currency, String detail) {
}
