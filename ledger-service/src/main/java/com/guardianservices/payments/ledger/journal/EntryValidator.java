package com.guardianservices.payments.ledger.journal;

import java.util.List;

/**
 * Invariant 1 in code: sum(DR) = sum(CR), at least two postings, positive amounts, one currency.
 * The deferred constraint trigger in V1 enforces the same rule in the database.
 */
public final class EntryValidator {

    private EntryValidator() {
    }

    public static void validate(List<PostingLine> lines) {
        if (lines == null || lines.size() < 2) {
            throw new UnbalancedEntryException("An entry needs at least two postings");
        }
        String currency = lines.get(0).currency();
        long debits = 0;
        long credits = 0;
        try {
            for (PostingLine line : lines) {
                if (line.amountMinor() <= 0) {
                    throw new UnbalancedEntryException("Posting amounts must be positive");
                }
                if (currency == null || !currency.equals(line.currency())) {
                    throw new UnbalancedEntryException("All postings in an entry must share one currency");
                }
                if (line.direction() == Direction.DR) {
                    debits = Math.addExact(debits, line.amountMinor());
                } else {
                    credits = Math.addExact(credits, line.amountMinor());
                }
            }
        } catch (ArithmeticException e) {
            throw new UnbalancedEntryException("Posting total overflows");
        }
        if (debits != credits) {
            throw new UnbalancedEntryException("Entry is unbalanced: DR=" + debits + " CR=" + credits);
        }
    }
}
