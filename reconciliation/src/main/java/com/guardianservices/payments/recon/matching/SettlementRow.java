package com.guardianservices.payments.recon.matching;

/** One line of the scheme's settlement file. */
public record SettlementRow(String endToEndId, long amountMinor, String currency, String status, int line) {

    public static final String SETTLED = "SETTLED";

    public boolean isSettled() {
        return SETTLED.equals(status);
    }
}
