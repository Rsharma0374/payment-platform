package com.guardianservices.payments.recon.matching;

/** The exceptions reconciliation can find (ARCHITECTURE section 11). A match is not a break. */
public enum BreakType {
    MISSING_IN_SETTLEMENT, MISSING_IN_LEDGER, AMOUNT_MISMATCH, DUPLICATE_IN_SETTLEMENT
}
