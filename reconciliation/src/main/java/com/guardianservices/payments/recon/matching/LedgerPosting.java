package com.guardianservices.payments.recon.matching;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.time.Instant;

/** A posting on a SETTLEMENT account, as served by the ledger's read API. Tolerates new fields from the ledger. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record LedgerPosting(long postingId, String entryId, String transferId, String endToEndId, String kind,
                            String description, String accountId, String direction, long amountMinor, String currency,
                            Instant postedAt) {
}
