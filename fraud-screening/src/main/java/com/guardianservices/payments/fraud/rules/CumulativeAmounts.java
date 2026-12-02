package com.guardianservices.payments.fraud.rules;

import java.time.Instant;

/** Rolling 24 h total of a debtor's screened amounts (Redis sorted set, one member per transfer). */
public interface CumulativeAmounts {

    /** Records the transfer once; recording the same transfer again changes nothing. */
    void record(String debtorAccount, String transferId, long amountMinor, Instant now);

    long total(String debtorAccount, Instant now);
}
