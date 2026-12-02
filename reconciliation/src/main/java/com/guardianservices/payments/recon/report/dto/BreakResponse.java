package com.guardianservices.payments.recon.report.dto;

import com.guardianservices.payments.recon.report.BreakRow;
import java.time.Instant;

public record BreakResponse(String breakId, String endToEndId, String type, Long ledgerAmountMinor,
                            Long settlementAmountMinor, String currency, String status, String detail,
                            String resolution, String resolvedBy, Instant resolvedAt, Instant createdAt) {

    public static BreakResponse of(BreakRow b) {
        return new BreakResponse(b.breakId().toString(), b.endToEndId(), b.type(), b.ledgerAmountMinor(),
                b.settlementAmountMinor(), b.currency(), b.status(), b.detail(), b.resolution(), b.resolvedBy(),
                b.resolvedAt(), b.createdAt());
    }
}
