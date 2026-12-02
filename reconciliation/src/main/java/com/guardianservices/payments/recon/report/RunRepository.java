package com.guardianservices.payments.recon.report;

import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class RunRepository {

    private static final String COLS = "run_id, business_date, status, triggered_by, ledger_count, settlement_count, "
            + "matched_count, break_count, ignored_count, ledger_total_minor, settlement_total_minor, "
            + "settlement_checksum, failure_reason, accepted_changed_file, run_count, started_at, finished_at";

    private static final RowMapper<RunRow> MAPPER = (rs, i) -> new RunRow(rs.getObject("run_id", UUID.class),
            rs.getObject("business_date", LocalDate.class), rs.getString("status"), rs.getString("triggered_by"),
            rs.getInt("ledger_count"), rs.getInt("settlement_count"), rs.getInt("matched_count"),
            rs.getInt("break_count"), rs.getInt("ignored_count"), rs.getLong("ledger_total_minor"),
            rs.getLong("settlement_total_minor"), rs.getString("settlement_checksum"), rs.getString("failure_reason"),
            rs.getBoolean("accepted_changed_file"), rs.getInt("run_count"),
            instant(rs.getObject("started_at", OffsetDateTime.class)),
            instant(rs.getObject("finished_at", OffsetDateTime.class)));

    private final JdbcClient jdbc;

    public RunRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    private static Instant instant(OffsetDateTime t) {
        return t == null ? null : t.toInstant();
    }

    private static OffsetDateTime utc(Instant t) {
        return t == null ? null : OffsetDateTime.ofInstant(t, ZoneOffset.UTC);
    }

    public Optional<RunRow> findByDateForUpdate(LocalDate date) {
        return jdbc.sql("SELECT " + COLS + " FROM runs WHERE business_date = :d FOR UPDATE").param("d", date)
                .query(MAPPER).optional();
    }

    public Optional<RunRow> findByDate(LocalDate date) {
        return jdbc.sql("SELECT " + COLS + " FROM runs WHERE business_date = :d").param("d", date).query(MAPPER)
                .optional();
    }

    public Optional<RunRow> findById(UUID id) {
        return jdbc.sql("SELECT " + COLS + " FROM runs WHERE run_id = :id").param("id", id).query(MAPPER).optional();
    }

    public List<RunRow> recent(int limit) {
        return jdbc.sql("SELECT " + COLS + " FROM runs ORDER BY business_date DESC LIMIT :n").param("n", limit)
                .query(MAPPER).list();
    }

    public void insertRunning(UUID id, LocalDate date, String by) {
        jdbc.sql("INSERT INTO runs (run_id, business_date, status, triggered_by) VALUES (:id, :d, 'RUNNING', :by)")
                .param("id", id).param("d", date).param("by", by).update();
    }

    /** A (re-)run starts: the finished figures of a previous run stay until the new one completes. */
    public void markRunning(UUID id, String by) {
        jdbc.sql("UPDATE runs SET status = 'RUNNING', triggered_by = :by, started_at = now(), finished_at = NULL, "
                        + "run_count = run_count + 1 WHERE run_id = :id").param("id", id).param("by", by).update();
    }

    public void complete(UUID id, int ledger, int settlement, int matched, int breaks, int ignored, long ledgerTotal,
                         long settlementTotal, String checksum, boolean acceptedChange) {
        jdbc.sql("UPDATE runs SET status = 'COMPLETED', finished_at = now(), failure_reason = NULL, "
                        + "ledger_count = :l, settlement_count = :s, matched_count = :m, break_count = :b, "
                        + "ignored_count = :i, ledger_total_minor = :lt, settlement_total_minor = :st, "
                        + "settlement_checksum = :c, accepted_changed_file = :a WHERE run_id = :id")
                .param("l", ledger).param("s", settlement).param("m", matched).param("b", breaks).param("i", ignored)
                .param("lt", ledgerTotal).param("st", settlementTotal).param("c", checksum).param("a", acceptedChange)
                .param("id", id).update();
    }

    /** A first-ever run failed. */
    public void fail(UUID id, String reason) {
        jdbc.sql("UPDATE runs SET status = 'FAILED', finished_at = now(), failure_reason = :r WHERE run_id = :id")
                .param("r", reason).param("id", id).update();
    }

    /** A re-run failed: put the earlier completed result back and only note what went wrong. */
    public void restore(RunRow prior, String note) {
        jdbc.sql("UPDATE runs SET status = :s, triggered_by = :by, started_at = :st, finished_at = :f, "
                        + "failure_reason = :r WHERE run_id = :id")
                .param("s", prior.status()).param("by", prior.triggeredBy()).param("st", utc(prior.startedAt()))
                .param("f", utc(prior.finishedAt())).param("r", note).param("id", prior.runId()).update();
    }
}
