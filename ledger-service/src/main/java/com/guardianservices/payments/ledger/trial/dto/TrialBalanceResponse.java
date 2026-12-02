package com.guardianservices.payments.ledger.trial.dto;

import java.time.Instant;
import java.util.List;

/**
 * The ledger's books at one instant. {@code balanced} is true only if, for every currency, debits equal credits,
 * posted balances net to zero and held balances equal the ACTIVE holds, and no account has drifted from its postings.
 */
public record TrialBalanceResponse(Instant asOf, boolean balanced, List<CurrencyTotals> currencies,
                                   List<String> driftAccounts) {

    public record CurrencyTotals(String currency, long accounts, long postedTotal, long customerTotal,
                                 long heldTotal, long activeHoldsTotal, long debitTotal, long creditTotal, long inFlightBalance,
                                 boolean balanced) {
    }
}
