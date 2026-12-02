package com.guardianservices.payments.recon.matching;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Fixtures that produce each outcome of ARCHITECTURE section 11. */
class MatcherTest {

    private final Matcher matcher = new Matcher();
    private long id = 1;

    private LedgerPosting paid(String e2e, long amount) {
        return new LedgerPosting(id++, "E" + id, "T" + id, e2e, "TRANSFER", "CREDIT", "ACC-900001", "DR", amount,
                "INR", Instant.now());
    }

    private LedgerPosting captured(String e2e, long amount) {
        return new LedgerPosting(id++, "E" + id, "T" + id, e2e, "TRANSFER", "CAPTURE", "ACC-900001", "CR", amount,
                "INR", Instant.now());
    }

    private LedgerPosting reversed(String e2e, long amount) {
        return new LedgerPosting(id++, "E" + id, "T" + id, e2e, "REVERSAL", "REVERSE_CAPTURE", "ACC-900001", "DR",
                amount, "INR", Instant.now());
    }

    private static SettlementRow row(String e2e, long amount, int line) {
        return new SettlementRow(e2e, amount, "INR", "SETTLED", line);
    }

    private static List<BreakType> types(MatchResult r) {
        return r.breaks().stream().map(Break::type).toList();
    }

    @Test
    void identicalSidesMatchWithNoBreaks() {
        MatchResult r = matcher.match(List.of(paid("E-1", 1_000), paid("E-2", 2_500)),
                List.of(row("E-1", 1_000, 2), row("E-2", 2_500, 3)));
        assertThat(r.matched()).isEqualTo(2);
        assertThat(r.breaks()).isEmpty();
        assertThat(r.ledgerCount()).isEqualTo(2);
        assertThat(r.settlementCount()).isEqualTo(2);
        assertThat(r.ledgerTotalMinor()).isEqualTo(3_500);
        assertThat(r.settlementTotalMinor()).isEqualTo(3_500);
    }

    @Test
    void aPaymentOnlyTheLedgerHasIsMissingInSettlement() {
        MatchResult r = matcher.match(List.of(paid("E-1", 1_000), paid("E-2", 700)), List.of(row("E-1", 1_000, 2)));
        assertThat(r.matched()).isEqualTo(1);
        assertThat(r.breaks()).singleElement().satisfies(b -> {
            assertThat(b.type()).isEqualTo(BreakType.MISSING_IN_SETTLEMENT);
            assertThat(b.endToEndId()).isEqualTo("E-2");
            assertThat(b.ledgerAmountMinor()).isEqualTo(700);
            assertThat(b.settlementAmountMinor()).isNull();
            assertThat(b.currency()).isEqualTo("INR");
        });
    }

    @Test
    void aPaymentOnlyTheSchemeHasIsMissingInLedger() {
        MatchResult r = matcher.match(List.of(paid("E-1", 1_000)), List.of(row("E-1", 1_000, 2), row("E-9", 450, 3)));
        assertThat(r.matched()).isEqualTo(1);
        assertThat(r.breaks()).singleElement().satisfies(b -> {
            assertThat(b.type()).isEqualTo(BreakType.MISSING_IN_LEDGER);
            assertThat(b.endToEndId()).isEqualTo("E-9");
            assertThat(b.ledgerAmountMinor()).isNull();
            assertThat(b.settlementAmountMinor()).isEqualTo(450);
        });
    }

    @Test
    void differentAmountsOrCurrenciesAreAnAmountMismatch() {
        MatchResult r = matcher.match(List.of(paid("E-1", 1_000), paid("E-2", 500)),
                List.of(row("E-1", 999, 2), new SettlementRow("E-2", 500, "USD", "SETTLED", 3)));
        assertThat(types(r)).containsExactly(BreakType.AMOUNT_MISMATCH, BreakType.AMOUNT_MISMATCH);
        assertThat(r.matched()).isZero();
        Break first = r.breaks().get(0);
        assertThat(first.ledgerAmountMinor()).isEqualTo(1_000);
        assertThat(first.settlementAmountMinor()).isEqualTo(999);
        assertThat(first.detail()).contains("1000").contains("999");
    }

    @Test
    void aPaymentSettledTwiceIsADuplicateEvenWhenBothAmountsAgree() {
        MatchResult r = matcher.match(List.of(paid("E-1", 1_000)),
                List.of(row("E-1", 1_000, 2), row("E-1", 1_000, 3), row("E-1", 1_000, 4)));
        assertThat(r.matched()).isEqualTo(1);                                   // the payment itself is matched
        assertThat(r.breaks()).singleElement().satisfies(b -> {
            assertThat(b.type()).isEqualTo(BreakType.DUPLICATE_IN_SETTLEMENT);
            assertThat(b.settlementAmountMinor()).isEqualTo(3_000);             // what the scheme actually moved
            assertThat(b.ledgerAmountMinor()).isEqualTo(1_000);
            assertThat(b.detail()).contains("3 times").contains("2").contains("4");
        });
        assertThat(r.settlementCount()).isEqualTo(1);                           // one payment, settled three times
        assertThat(r.settlementTotalMinor()).isEqualTo(3_000);
    }

    @Test
    void aDuplicateWithNoLedgerPayoutIsBothADuplicateAndMissingInLedger() {
        MatchResult r = matcher.match(List.of(), List.of(row("E-7", 800, 2), row("E-7", 800, 3)));
        assertThat(types(r)).containsExactlyInAnyOrder(BreakType.MISSING_IN_LEDGER, BreakType.DUPLICATE_IN_SETTLEMENT);
        assertThat(r.matched()).isZero();
    }

    @Test
    void aDuplicateWhoseFirstRowDiffersFromTheLedgerIsAlsoAMismatch() {
        MatchResult r = matcher.match(List.of(paid("E-1", 1_000)), List.of(row("E-1", 900, 2), row("E-1", 900, 3)));
        assertThat(types(r)).containsExactlyInAnyOrder(BreakType.AMOUNT_MISMATCH, BreakType.DUPLICATE_IN_SETTLEMENT);
    }

    @Test
    void aCapturedThenReversedPaymentIsNeitherSettledNorABreak() {
        // money went into the in-flight account and came back out as a reversal: the scheme never saw it
        MatchResult r = matcher.match(List.of(captured("E-1", 1_000), reversed("E-1", 1_000), captured("E-2", 50),
                paid("E-2", 50)), List.of(row("E-2", 50, 2)));
        assertThat(r.breaks()).isEmpty();
        assertThat(r.matched()).isEqualTo(1);
        assertThat(r.ledgerCount()).isEqualTo(1);
        assertThat(r.ledgerTotalMinor()).isEqualTo(50);
    }

    @Test
    void onlySettledRowsCountOthersAreReportedAsIgnored() {
        MatchResult r = matcher.match(List.of(paid("E-1", 1_000)),
                List.of(row("E-1", 1_000, 2), new SettlementRow("E-2", 300, "INR", "REJECTED", 3),
                        new SettlementRow("E-3", 300, "INR", "RETURNED", 4)));
        assertThat(r.breaks()).isEmpty();                                       // rejected rows are not settlements
        assertThat(r.ignoredCount()).isEqualTo(2);
        assertThat(r.settlementCount()).isEqualTo(1);
    }

    @Test
    void aPayoutTheSchemeOnlyRejectedIsMissingInSettlement() {
        MatchResult r = matcher.match(List.of(paid("E-1", 1_000)),
                List.of(new SettlementRow("E-1", 1_000, "INR", "REJECTED", 2)));
        assertThat(types(r)).containsExactly(BreakType.MISSING_IN_SETTLEMENT);
        assertThat(r.ignoredCount()).isEqualTo(1);
    }

    @Test
    void ledgerEntriesWithoutAnEndToEndIdAreSurfacedNotHidden() {
        LedgerPosting legacy = new LedgerPosting(1, "E", "T-legacy", null, "TRANSFER", "CREDIT", "ACC-900001", "DR", 40,
                "INR", Instant.now());
        MatchResult r = matcher.match(List.of(legacy), List.of());
        assertThat(r.breaks()).singleElement().satisfies(b -> {
            assertThat(b.type()).isEqualTo(BreakType.MISSING_IN_SETTLEMENT);
            assertThat(b.endToEndId()).isEqualTo("NO-E2E:T-legacy");
        });
    }

    @Test
    void allFourBreakTypesAtOnceAreReportedInAStableOrder() {
        List<LedgerPosting> ledger = new ArrayList<>(List.of(paid("A-OK", 100), paid("B-ONLY-LEDGER", 200),
                paid("D-DIFF", 400), paid("E-DUP", 500)));
        List<SettlementRow> file = List.of(row("A-OK", 100, 2), row("C-ONLY-FILE", 300, 3), row("D-DIFF", 399, 4),
                row("E-DUP", 500, 5), row("E-DUP", 500, 6));
        MatchResult r = matcher.match(ledger, file);

        assertThat(r.matched()).isEqualTo(2);                                   // A-OK and E-DUP's payment
        assertThat(r.breaks()).extracting(Break::endToEndId, Break::type).containsExactly(
                org.assertj.core.api.Assertions.tuple("B-ONLY-LEDGER", BreakType.MISSING_IN_SETTLEMENT),
                org.assertj.core.api.Assertions.tuple("C-ONLY-FILE", BreakType.MISSING_IN_LEDGER),
                org.assertj.core.api.Assertions.tuple("D-DIFF", BreakType.AMOUNT_MISMATCH),
                org.assertj.core.api.Assertions.tuple("E-DUP", BreakType.DUPLICATE_IN_SETTLEMENT));
        // the same inputs in a different order give the same answer
        List<LedgerPosting> shuffledLedger = new ArrayList<>(ledger);
        java.util.Collections.reverse(shuffledLedger);
        List<SettlementRow> shuffledFile = new ArrayList<>(file);
        java.util.Collections.reverse(shuffledFile);
        assertThat(matcher.match(shuffledLedger, shuffledFile).breaks()).extracting(Break::endToEndId, Break::type)
                .containsExactlyElementsOf(r.breaks().stream().map(b -> org.assertj.core.api.Assertions
                        .tuple(b.endToEndId(), b.type())).toList());
    }

    @Test
    void emptyInputsReconcileTrivially() {
        MatchResult r = matcher.match(List.of(), List.of());
        assertThat(r.matched()).isZero();
        assertThat(r.breaks()).isEmpty();
        assertThat(r.ledgerTotalMinor()).isZero();
    }
}
