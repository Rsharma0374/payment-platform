package com.guardianservices.payments.ledger.journal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.constraints.Size;

/** Property: any generated entry either balances (and is accepted) or is rejected. */
class EntryValidatorPropertyTest {

    private static PostingLine line(Direction d, long amount) {
        return new PostingLine("ACC-1000", d, amount, "INR");
    }

    @Provide
    Arbitrary<List<PostingLine>> arbitraryLines() {
        Arbitrary<PostingLine> one = Arbitraries.longs().between(-5, 1_000_000)
                .flatMap(a -> Arbitraries.of(Direction.values()).map(d -> line(d, a)));
        return one.list().ofMinSize(0).ofMaxSize(8);
    }

    @Property
    boolean acceptedIffBalancedAndWellFormed(@ForAll("arbitraryLines") List<PostingLine> lines) {
        long dr = lines.stream().filter(l -> l.direction() == Direction.DR).mapToLong(PostingLine::amountMinor).sum();
        long cr = lines.stream().filter(l -> l.direction() == Direction.CR).mapToLong(PostingLine::amountMinor).sum();
        boolean wellFormed = lines.size() >= 2 && lines.stream().allMatch(l -> l.amountMinor() > 0);
        boolean shouldPass = wellFormed && dr == cr;
        try {
            EntryValidator.validate(lines);
            return shouldPass;
        } catch (UnbalancedEntryException e) {
            return !shouldPass;
        }
    }

    @Property
    void everyBalancedEntryIsAccepted(@ForAll @Size(min = 1, max = 6) List<@net.jqwik.api.constraints.LongRange(min = 1,
            max = 1_000_000_000L) Long> amounts, @ForAll("splits") int seed) {
        List<PostingLine> lines = new ArrayList<>();
        long total = 0;
        for (long a : amounts) {
            lines.add(line(Direction.DR, a));
            total += a;
        }
        // Split the credit side into arbitrary non-empty parts summing to the debit total.
        long remaining = total;
        int parts = Math.min(Math.max(1, seed), (int) Math.min(remaining, 5));
        for (int i = 0; i < parts - 1; i++) {
            long piece = Math.max(1, remaining / (parts - i));
            lines.add(line(Direction.CR, piece));
            remaining -= piece;
        }
        lines.add(line(Direction.CR, remaining));
        Collections.shuffle(lines);
        assertThatCode(() -> EntryValidator.validate(lines)).doesNotThrowAnyException();
    }

    @Provide
    Arbitrary<Integer> splits() {
        return Arbitraries.integers().between(1, 5);
    }

    @Property
    void anyOneSidedMutationIsRejected(@ForAll @net.jqwik.api.constraints.LongRange(min = 1, max = 1_000_000L) long amount,
                                       @ForAll @net.jqwik.api.constraints.LongRange(min = 1, max = 1_000L) long drift) {
        List<PostingLine> lines = List.of(line(Direction.DR, amount), line(Direction.CR, amount + drift));
        assertThatThrownBy(() -> EntryValidator.validate(lines)).isInstanceOf(UnbalancedEntryException.class);
    }

    @Property
    void overflowIsRejectedNotWrapped() {
        List<PostingLine> lines = List.of(line(Direction.DR, Long.MAX_VALUE), line(Direction.DR, Long.MAX_VALUE),
                line(Direction.CR, Long.MAX_VALUE));
        assertThatThrownBy(() -> EntryValidator.validate(lines)).isInstanceOf(UnbalancedEntryException.class);
    }

    @Property
    void mixedCurrenciesAreRejected() {
        List<PostingLine> lines = List.of(new PostingLine("ACC-1000", Direction.DR, 10, "INR"),
                new PostingLine("ACC-1001", Direction.CR, 10, "USD"));
        assertThatThrownBy(() -> EntryValidator.validate(lines)).isInstanceOf(UnbalancedEntryException.class);
        assertThat(lines).hasSize(2);
    }
}
