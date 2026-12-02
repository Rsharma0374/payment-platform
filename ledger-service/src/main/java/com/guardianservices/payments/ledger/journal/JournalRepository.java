package com.guardianservices.payments.ledger.journal;

import com.guardianservices.payments.ledger.account.dto.StatementLine;
import com.guardianservices.payments.ledger.settlement.dto.SettlementPosting;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class JournalRepository {

    private final JdbcClient jdbc;

    public JournalRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void insertEntry(UUID entryId, String transferId, JournalKind kind, UUID reverses, String description,
                            String createdBy, UUID commandId, String endToEndId) {
        jdbc.sql("INSERT INTO journal_entries (entry_id, transfer_id, kind, reverses_entry_id, description, "
                        + "posted_at, created_by, command_id, end_to_end_id) "
                        + "VALUES (:id, :t, :k, :r, :d, now(), :by, :cmd, :e2e)")
                .param("id", entryId).param("t", transferId).param("k", kind.name())
                .param("r", reverses).param("d", description).param("by", createdBy).param("cmd", commandId)
                .param("e2e", endToEndId).update();
    }

    public void insertPosting(UUID entryId, int seq, PostingLine line) {
        jdbc.sql("INSERT INTO postings (entry_id, account_id, direction, amount_minor, currency, seq) "
                        + "VALUES (:e, :a, :d, :amt, :ccy, :seq)")
                .param("e", entryId).param("a", line.accountId()).param("d", line.direction().name())
                .param("amt", line.amountMinor()).param("ccy", line.currency()).param("seq", seq).update();
    }

    public Optional<UUID> findEntryId(String transferId, String description) {
        return jdbc.sql("SELECT entry_id FROM journal_entries WHERE transfer_id = :t AND description = :d "
                        + "AND kind = 'TRANSFER' ORDER BY posted_at LIMIT 1")
                .param("t", transferId).param("d", description)
                .query((rs, i) -> rs.getObject("entry_id", UUID.class)).optional();
    }

    public Optional<UUID> findReversalOf(UUID entryId) {
        return jdbc.sql("SELECT entry_id FROM journal_entries WHERE reverses_entry_id = :e LIMIT 1")
                .param("e", entryId).query((rs, i) -> rs.getObject("entry_id", UUID.class)).optional();
    }

    /** The posting on the given side of an entry (entries built by this service have one per side). */
    public Optional<PostingLine> findPosting(UUID entryId, Direction direction) {
        return jdbc.sql("SELECT account_id, direction, amount_minor, currency FROM postings "
                        + "WHERE entry_id = :e AND direction = :d ORDER BY seq LIMIT 1")
                .param("e", entryId).param("d", direction.name())
                .query((rs, i) -> new PostingLine(rs.getString("account_id"),
                        Direction.valueOf(rs.getString("direction")), rs.getLong("amount_minor"),
                        rs.getString("currency"))).optional();
    }

    public List<StatementLine> statement(String accountId, Instant fromInclusive, Instant toExclusive, int limit) {
        return jdbc.sql("SELECT p.posting_id, p.entry_id, e.transfer_id, e.kind, e.description, p.direction, "
                        + "p.amount_minor, p.currency, e.posted_at FROM postings p "
                        + "JOIN journal_entries e ON e.entry_id = p.entry_id "
                        + "WHERE p.account_id = :a AND e.posted_at >= :from AND e.posted_at < :to "
                        + "ORDER BY p.posting_id LIMIT :lim")
                .param("a", accountId).param("from", OffsetDateTime.ofInstant(fromInclusive, ZoneOffset.UTC))
                .param("to", OffsetDateTime.ofInstant(toExclusive, ZoneOffset.UTC)).param("lim", limit)
                .query((rs, i) -> new StatementLine(rs.getLong("posting_id"), rs.getString("entry_id"),
                        rs.getString("transfer_id"), rs.getString("kind"), rs.getString("description"),
                        rs.getString("direction"), rs.getLong("amount_minor"), rs.getString("currency"),
                        rs.getObject("posted_at", OffsetDateTime.class).toInstant()))
                .list();
    }

    /** Postings on SETTLEMENT-type accounts in a time window, keyset-paged by posting id (reconciliation input). */
    public List<SettlementPosting> settlementPostings(Instant fromInclusive, Instant toExclusive, long afterId,
                                                      int limit) {
        return jdbc.sql("SELECT p.posting_id, p.entry_id, e.transfer_id, e.end_to_end_id, e.kind, e.description, "
                        + "p.account_id, p.direction, p.amount_minor, p.currency, e.posted_at FROM postings p "
                        + "JOIN journal_entries e ON e.entry_id = p.entry_id "
                        + "JOIN accounts a ON a.account_id = p.account_id "
                        + "WHERE a.type = 'SETTLEMENT' AND e.posted_at >= :from AND e.posted_at < :to "
                        + "AND p.posting_id > :after ORDER BY p.posting_id LIMIT :lim")
                .param("from", OffsetDateTime.ofInstant(fromInclusive, ZoneOffset.UTC))
                .param("to", OffsetDateTime.ofInstant(toExclusive, ZoneOffset.UTC)).param("after", afterId)
                .param("lim", limit)
                .query((rs, i) -> new SettlementPosting(rs.getLong("posting_id"), rs.getString("entry_id"),
                        rs.getString("transfer_id"), rs.getString("end_to_end_id"), rs.getString("kind"),
                        rs.getString("description"), rs.getString("account_id"), rs.getString("direction"),
                        rs.getLong("amount_minor"), rs.getString("currency"),
                        rs.getObject("posted_at", OffsetDateTime.class).toInstant())).list();
    }

    /** Invariant 3: accounts whose cached posted_balance differs from SUM(CR) - SUM(DR). */
    public List<String> accountsWithBalanceDrift() {
        return jdbc.sql("SELECT a.account_id FROM accounts a LEFT JOIN ("
                        + "SELECT account_id, SUM(CASE direction WHEN 'CR' THEN amount_minor ELSE -amount_minor END) AS s "
                        + "FROM postings GROUP BY account_id) p ON p.account_id = a.account_id "
                        + "WHERE a.posted_balance <> COALESCE(p.s, 0) ORDER BY a.account_id")
                .query(String.class).list();
    }
}
