package com.guardianservices.payments.recon.report.dto;

import com.guardianservices.payments.recon.report.RunRow;
import java.time.Instant;
import java.time.LocalDate;

public record RunResponse(String runId, LocalDate businessDate, String status, String triggeredBy, int ledgerCount,
                          int settlementCount, int matchedCount, int breakCount, int ignoredCount,
                          long ledgerTotalMinor, long settlementTotalMinor, String settlementChecksum,
                          String failureReason, boolean acceptedChangedFile, int runCount, Instant startedAt,
                          Instant finishedAt) {

    public static RunResponse of(RunRow r) {
        return new RunResponse(r.runId().toString(), r.businessDate(), r.status(), r.triggeredBy(), r.ledgerCount(),
                r.settlementCount(), r.matchedCount(), r.breakCount(), r.ignoredCount(), r.ledgerTotalMinor(),
                r.settlementTotalMinor(), r.settlementChecksum(), r.failureReason(), r.acceptedChangedFile(),
                r.runCount(), r.startedAt(), r.finishedAt());
    }
}
