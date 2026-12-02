package com.guardianservices.payments.recon.matching;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * Matches the ledger against the settlement file on {@code endToEndId} (ARCHITECTURE section 11). Pure: no I/O.
 *
 * <p>Ledger side: a payment "settled" when the in-flight settlement account paid it out, i.e. the DR posting of the
 * {@code CREDIT} journal entry. The capture (CR) and a reversal (DR of {@code REVERSE_CAPTURE}) are not settlements,
 * so a payment that was captured and then reversed correctly appears on neither side.
 * Settlement side: only rows with status SETTLED count; others are reported in {@code ignoredCount}.
 */
@Component
public class Matcher {

    /** The journal entry description of the leg that pays the creditor out of the in-flight account. */
    public static final String SETTLED_LEG = "CREDIT";

    private record Side(long amount, String currency, int count) {
    }

    public MatchResult match(Collection<LedgerPosting> postings, List<SettlementRow> rows) {
        Map<String, Side> ledger = ledgerSide(postings);
        Map<String, List<SettlementRow>> settled = new LinkedHashMap<>();
        int ignored = 0;
        for (SettlementRow r : rows) {
            if (r.isSettled()) {
                settled.computeIfAbsent(r.endToEndId(), k -> new ArrayList<>()).add(r);
            } else {
                ignored++;
            }
        }

        Set<String> keys = new LinkedHashSet<>(ledger.keySet());
        keys.addAll(settled.keySet());
        List<Break> breaks = new ArrayList<>();
        int matched = 0;
        long ledgerTotal = 0;
        long settlementTotal = 0;
        for (Side s : ledger.values()) {
            ledgerTotal = Math.addExact(ledgerTotal, s.amount());
        }
        for (String key : keys) {
            Side l = ledger.get(key);
            List<SettlementRow> s = settled.get(key);
            SettlementRow first = s == null ? null : s.get(0);
            if (s != null) {
                for (SettlementRow r : s) {
                    settlementTotal = Math.addExact(settlementTotal, r.amountMinor());
                }
            }
            if (s != null && s.size() > 1) {
                long sum = s.stream().mapToLong(SettlementRow::amountMinor).sum();
                breaks.add(new Break(key, BreakType.DUPLICATE_IN_SETTLEMENT, l == null ? null : l.amount(), sum,
                        first.currency(), "settled " + s.size() + " times (lines "
                                + s.stream().map(r -> String.valueOf(r.line())).toList() + ")"));
            }
            if (l != null && first == null) {
                breaks.add(new Break(key, BreakType.MISSING_IN_SETTLEMENT, l.amount(), null, l.currency(),
                        "the ledger paid this out; the scheme did not settle it"));
            } else if (l == null) {
                breaks.add(new Break(key, BreakType.MISSING_IN_LEDGER, null, first.amountMinor(), first.currency(),
                        "the scheme settled this; the ledger shows no payout"));
            } else if (l.amount() != first.amountMinor() || !l.currency().equals(first.currency())) {
                breaks.add(new Break(key, BreakType.AMOUNT_MISMATCH, l.amount(), first.amountMinor(), l.currency(),
                        "ledger " + l.currency() + " " + l.amount() + " vs settlement " + first.currency() + " "
                                + first.amountMinor()));
            } else {
                matched++;
            }
        }
        breaks.sort(Comparator.comparing(Break::endToEndId).thenComparing(Break::type));
        return new MatchResult(matched, ledger.size(), settled.size(), ignored, ledgerTotal, settlementTotal,
                List.copyOf(breaks));
    }

    private Map<String, Side> ledgerSide(Collection<LedgerPosting> postings) {
        Map<String, Side> out = new LinkedHashMap<>();
        for (LedgerPosting p : postings) {
            if (!"DR".equals(p.direction()) || !SETTLED_LEG.equals(p.description()) || !"TRANSFER".equals(p.kind())) {
                continue;
            }
            // entries from before the endToEndId was recorded cannot be matched; surface them, do not hide them
            String key = p.endToEndId() != null ? p.endToEndId() : "NO-E2E:" + p.transferId();
            out.merge(key, new Side(p.amountMinor(), p.currency(), 1), (a, b) -> new Side(
                    Math.addExact(a.amount(), b.amount()), a.currency(), a.count() + b.count()));
        }
        return out;
    }
}
