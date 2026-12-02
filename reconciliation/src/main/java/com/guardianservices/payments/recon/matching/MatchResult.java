package com.guardianservices.payments.recon.matching;

import java.util.List;

/**
 * @param ledgerCount     distinct payments that left the in-flight account today
 * @param settlementCount distinct payments the scheme settled today
 * @param ignoredCount    settlement rows that are not SETTLED (rejected / returned / pending)
 */
public record MatchResult(int matched, int ledgerCount, int settlementCount, int ignoredCount, long ledgerTotalMinor,
                          long settlementTotalMinor, List<Break> breaks) {
}
