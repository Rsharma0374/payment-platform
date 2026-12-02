package com.guardianservices.payments.ledger.journal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.guardianservices.payments.common.ids.Ids;
import com.guardianservices.payments.ledger.support.LedgerIntegrationTest;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** SECURITY.md A5 / invariants 1, 2 and 5, proven against Postgres as the real non-superuser app role. */
class JournalGrantsIT extends LedgerIntegrationTest {

    private UUID entryId;
    private String debtor;

    @BeforeEach
    void anEntryExists() {
        debtor = customer(1_000);
        entryId = jdbc.queryForObject("SELECT entry_id FROM journal_entries ORDER BY posted_at DESC LIMIT 1",
                UUID.class);
    }

    @Test
    void applicationRoleIsNotASuperuser() {
        assertThat(jdbc.queryForObject("SELECT current_user", String.class)).isEqualTo("ledger_svc");
        assertThat(jdbc.queryForObject("SELECT rolsuper FROM pg_roles WHERE rolname = current_user", Boolean.class))
                .isFalse();
    }

    @Test
    void postingsAreAppendOnly() {
        assertThatThrownBy(() -> jdbc.update("UPDATE postings SET amount_minor = 1 WHERE entry_id = ?", entryId))
                .rootCause().hasMessageContaining("permission denied");
        assertThatThrownBy(() -> jdbc.update("DELETE FROM postings WHERE entry_id = ?", entryId))
                .rootCause().hasMessageContaining("permission denied");
        assertThatThrownBy(() -> jdbc.execute("TRUNCATE postings")).rootCause().hasMessageContaining("permission denied");
    }

    @Test
    void journalEntriesAreAppendOnly() {
        assertThatThrownBy(() -> jdbc.update("UPDATE journal_entries SET description = 'tampered' WHERE entry_id = ?",
                entryId)).rootCause().hasMessageContaining("permission denied");
        assertThatThrownBy(() -> jdbc.update("DELETE FROM journal_entries WHERE entry_id = ?", entryId))
                .rootCause().hasMessageContaining("permission denied");
        assertThatThrownBy(() -> jdbc.execute("TRUNCATE journal_entries")).rootCause().hasMessageContaining("permission denied");
    }

    @Test
    void insertAndSelectStillWorkAndMutableTablesAreUnaffected() {
        assertThat(jdbc.queryForObject("SELECT count(*) FROM postings", Long.class)).isPositive();
        assertThat(jdbc.update("UPDATE accounts SET updated_at = now() WHERE account_id = ?", debtor)).isEqualTo(1);
    }

    @Test
    void databaseRejectsAnUnbalancedEntryAtCommit() {
        UUID id = Ids.newId();
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> {
            jdbc.update("INSERT INTO journal_entries VALUES (?, NULL, 'ADJUSTMENT', NULL, 'bad', now(), 't', ?)",
                    id, Ids.newId());
            jdbc.update("INSERT INTO postings (entry_id, account_id, direction, amount_minor, currency, seq) "
                    + "VALUES (?, ?, 'DR', 100, 'INR', 1)", id, debtor);
        })).hasMessageContaining("unbalanced");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM journal_entries WHERE entry_id = ?", Long.class, id))
                .isZero();
    }

    @Test
    void databaseRejectsAnEntryWithNoPostings() {
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> jdbc.update(
                "INSERT INTO journal_entries VALUES (?, NULL, 'ADJUSTMENT', NULL, 'empty', now(), 't', ?)",
                Ids.newId(), Ids.newId()))).hasMessageContaining("no postings");
    }

    @Test
    void oneCommandIdProducesAtMostOneEntry() {
        UUID commandId = Ids.newId();
        tx.executeWithoutResult(s -> journal.post(commandId, null, JournalKind.ADJUSTMENT, null, "once", "t",
                java.util.List.of(PostingLine.debit("ACC-900001", 5, "INR"), PostingLine.credit(debtor, 5, "INR")),
                java.util.Map.of()));
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> journal.post(commandId, null, JournalKind.ADJUSTMENT,
                null, "twice", "t", java.util.List.of(PostingLine.debit("ACC-900001", 5, "INR"),
                        PostingLine.credit(debtor, 5, "INR")), java.util.Map.of())))
                .hasMessageContaining("command_id");
    }

    @Test
    void customerAvailableBalanceCanNeverGoNegativeEvenIfCodeIsBypassed() {
        assertThatThrownBy(() -> jdbc.update("UPDATE accounts SET held_balance = posted_balance + 1 "
                + "WHERE account_id = ?", debtor)).hasMessageContaining("accounts_customer_available_nonneg");
    }

    @Test
    void codeRejectsUnbalancedEntriesBeforeTheyReachTheDatabase() {
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> journal.post(Ids.newId(), null, JournalKind.ADJUSTMENT,
                null, "x", "t", java.util.List.of(PostingLine.debit("ACC-900001", 5, "INR"),
                        PostingLine.credit(debtor, 4, "INR")), java.util.Map.of())))
                .isInstanceOf(UnbalancedEntryException.class);
    }
}
