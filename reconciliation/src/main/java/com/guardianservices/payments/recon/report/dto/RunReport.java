package com.guardianservices.payments.recon.report.dto;

import java.util.List;
import java.util.Map;

/** The report for a date: the run, totals, and the break list (capped; {@code truncated} says if it was). */
public record RunReport(RunResponse run, Totals totals, List<BreakResponse> breaks, boolean truncated) {

    public record Totals(int matched, int breaks, int openBreaks, Map<String, Integer> breaksByType,
                         Map<String, Integer> breaksByStatus, long ledgerTotalMinor, long settlementTotalMinor,
                         long differenceMinor) {
    }
}
