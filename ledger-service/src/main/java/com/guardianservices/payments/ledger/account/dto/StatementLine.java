package com.guardianservices.payments.ledger.account.dto;

import java.time.Instant;

public record StatementLine(long postingId, String entryId, String transferId, String kind, String description,
                            String direction, long amountMinor, String currency, Instant postedAt) {
}
