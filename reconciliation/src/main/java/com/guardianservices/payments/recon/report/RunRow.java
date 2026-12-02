package com.guardianservices.payments.recon.report;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

public record RunRow(UUID runId, LocalDate businessDate, String status, String triggeredBy, int ledgerCount,
                     int settlementCount, int matchedCount, int breakCount, int ignoredCount, long ledgerTotalMinor,
                     long settlementTotalMinor, String settlementChecksum, String failureReason,
                     boolean acceptedChangedFile, int runCount, Instant startedAt, Instant finishedAt) {
}
