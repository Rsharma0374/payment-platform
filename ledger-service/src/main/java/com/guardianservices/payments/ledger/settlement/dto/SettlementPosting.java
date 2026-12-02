package com.guardianservices.payments.ledger.settlement.dto;

import java.time.Instant;

/** One posting on a SETTLEMENT account. {@code endToEndId} is null for entries made before it was recorded. */
public record SettlementPosting(long postingId, String entryId, String transferId, String endToEndId, String kind,
                                String description, String accountId, String direction, long amountMinor,
                                String currency, Instant postedAt) {
}
