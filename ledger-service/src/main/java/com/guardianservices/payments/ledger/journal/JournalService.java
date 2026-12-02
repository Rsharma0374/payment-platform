package com.guardianservices.payments.ledger.journal;

import com.guardianservices.payments.common.errors.ErrorCode;
import com.guardianservices.payments.common.errors.PaymentsException;
import com.guardianservices.payments.common.ids.Ids;
import com.guardianservices.payments.ledger.account.AccountRow;
import com.guardianservices.payments.ledger.account.AccountType;
import com.guardianservices.payments.ledger.account.repository.AccountRepository;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** The only writer of journal entries and postings. */
@Service
public class JournalService {

    private final JournalRepository journal;
    private final AccountRepository accounts;
    private final MeterRegistry meters;

    public JournalService(JournalRepository journal, AccountRepository accounts, MeterRegistry meters) {
        this.journal = journal;
        this.accounts = accounts;
        this.meters = meters;
    }

    /**
     * Posts a balanced entry and applies the matching balance changes in the caller's transaction.
     * SETTLEMENT accounts are locked first (pessimistic) and customer accounts second (optimistic version
     * check) so concurrent transfers always take locks in the same order; all account locks are taken before
     * the entry and postings are inserted.
     *
     * @param heldDeltas change to held_balance per account (e.g. capture releases the hold it consumes)
     * @return the new entry id
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public UUID post(UUID commandId, String transferId, JournalKind kind, UUID reverses, String description,
                     String createdBy, List<PostingLine> lines, Map<String, Long> heldDeltas) {
        return post(commandId, transferId, kind, reverses, description, createdBy, lines, heldDeltas, null);
    }

    /** As above, recording the payment's endToEndId on the entry so reconciliation can match it to the scheme file. */
    @Transactional(propagation = Propagation.MANDATORY)
    public UUID post(UUID commandId, String transferId, JournalKind kind, UUID reverses, String description,
                     String createdBy, List<PostingLine> lines, Map<String, Long> heldDeltas, String endToEndId) {
        EntryValidator.validate(lines);

        Map<String, Long> postedDeltas = new TreeMap<>();
        for (PostingLine line : lines) {
            long signed = line.direction() == Direction.CR ? line.amountMinor() : -line.amountMinor();
            postedDeltas.merge(line.accountId(), signed, Math::addExact);
        }
        Map<String, Long> held = new TreeMap<>(heldDeltas);
        Map<String, String> currencies = new TreeMap<>();
        lines.forEach(l -> currencies.put(l.accountId(), l.currency()));

        List<AccountRow> rows = new ArrayList<>();
        java.util.stream.Stream.concat(postedDeltas.keySet().stream(), held.keySet().stream()).distinct().sorted()
                .forEach(id -> rows.add(accounts.find(id).orElseThrow(
                        () -> new PaymentsException(ErrorCode.NOT_FOUND, "Account not found: " + id))));
        rows.sort(Comparator.comparing((AccountRow r) -> r.type() != AccountType.SETTLEMENT)
                .thenComparing(AccountRow::accountId));

        for (AccountRow row : rows) {
            // Rows are processed settlement-first, so by the time a customer row is re-read here every settlement
            // lock is held: the version seen is fresh and serialised transfers do not collide on it.
            AccountRow current = row.type() == AccountType.SETTLEMENT
                    ? accounts.lockForUpdate(row.accountId()).orElseThrow()
                    : accounts.find(row.accountId()).orElseThrow();
            String currency = currencies.get(current.accountId());
            if (currency != null && !currency.equals(current.currency())) {
                throw new PaymentsException(ErrorCode.VALIDATION_FAILED,
                        "Currency mismatch on account " + current.accountId());
            }
            long postedDelta = postedDeltas.getOrDefault(current.accountId(), 0L);
            long heldDelta = held.getOrDefault(current.accountId(), 0L);
            if (current.type() == AccountType.CUSTOMER
                    && current.postedBalance() + postedDelta - (current.heldBalance() + heldDelta) < 0) {
                throw new PaymentsException(ErrorCode.INSUFFICIENT_FUNDS,
                        "Insufficient available balance on " + current.accountId());
            }
            accounts.applyDelta(current, postedDelta, heldDelta);
        }

        // Postings go in last: their foreign keys take KEY SHARE locks on the accounts, and asking for a stronger
        // lock on a row we already share-locked is what deadlocks two concurrent transfers.
        UUID entryId = Ids.newId();
        journal.insertEntry(entryId, transferId, kind, reverses, description, createdBy, commandId, endToEndId);
        int seq = 1;
        for (PostingLine line : lines) {
            journal.insertPosting(entryId, seq++, line);
        }

        countAfterCommit(kind);
        return entryId;
    }

    private void countAfterCommit(JournalKind kind) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                meters.counter("ledger.entries", "kind", kind.name()).increment();
            }
        });
    }
}
