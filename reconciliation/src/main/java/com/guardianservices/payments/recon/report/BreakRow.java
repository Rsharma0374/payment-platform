package com.guardianservices.payments.recon.report;

import java.time.Instant;
import java.util.UUID;

public record BreakRow(UUID breakId, UUID runId, String endToEndId, String type, Long ledgerAmountMinor,
                       Long settlementAmountMinor, String currency, String status, String detail, String resolution,
                       String resolvedBy, Instant resolvedAt, Instant createdAt, Instant updatedAt) {
}
