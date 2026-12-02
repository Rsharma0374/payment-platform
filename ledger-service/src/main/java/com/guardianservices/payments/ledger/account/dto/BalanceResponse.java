package com.guardianservices.payments.ledger.account.dto;

import java.time.Instant;

public record BalanceResponse(String accountId, String currency, String status, long postedMinor, long heldMinor,
                              long availableMinor, Instant asOf) {
}
