package com.guardianservices.payments.recon.report;

import com.guardianservices.payments.recon.matching.Break;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class BreakRepository {

    public record Event(long id, String fromStatus, String toStatus, String actor, String note, Instant at) {
    }

    private static final String COLS = "break_id, run_id, end_to_end_id, type, ledger_amount_minor, "
            + "settlement_amount_minor, currency, status, detail, resolution, resolved_by, resolved_at, created_at, "
            + "updated_at";

    private static final RowMapper<BreakRow> MAPPER = (rs, i) -> new BreakRow(rs.getObject("break_id", UUID.class),
            rs.getObject("run_id", UUID.class), rs.getString("end_to_end_id"), rs.getString("type"),
            (Long) rs.getObject("ledger_amount_minor"), (Long) rs.getObject("settlement_amount_minor"),
            rs.getString("currency"), rs.getString("status"), rs.getString("detail"), rs.getString("resolution"),
            rs.getString("resolved_by"), instant(rs.getObject("resolved_at", OffsetDateTime.class)),
            instant(rs.getObject("created_at", OffsetDateTime.class)),
            instant(rs.getObject("updated_at", OffsetDateTime.class)));

    private final JdbcClient jdbc;

    public BreakRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    private static Instant instant(OffsetDateTime t) {
        return t == null ? null : t.toInstant();
    }

    public List<BreakRow> forRun(UUID runId, int limit) {
        return jdbc.sql("SELECT " + COLS + " FROM breaks WHERE run_id = :r ORDER BY end_to_end_id, type LIMIT :n")
                .param("r", runId).param("n", limit).query(MAPPER).list();
    }

    public Optional<BreakRow> find(UUID id) {
        return jdbc.sql("SELECT " + COLS + " FROM breaks WHERE break_id = :id").param("id", id).query(MAPPER)
                .optional();
    }

    public Optional<BreakRow> findForUpdate(UUID id) {
        return jdbc.sql("SELECT " + COLS + " FROM breaks WHERE break_id = :id FOR UPDATE").param("id", id)
                .query(MAPPER).optional();
    }

    public void insert(UUID id, UUID runId, Break b) {
        jdbc.sql("INSERT INTO breaks (break_id, run_id, end_to_end_id, type, ledger_amount_minor, "
                        + "settlement_amount_minor, currency, status, detail) VALUES (:id, :r, :e, :t, :la, :sa, :c, "
                        + "'OPEN', :d)")
                .param("id", id).param("r", runId).param("e", b.endToEndId()).param("t", b.type().name())
                .param("la", b.ledgerAmountMinor()).param("sa", b.settlementAmountMinor()).param("c", b.currency())
                .param("d", b.detail()).update();
    }

    /** The data under a still-standing break may change between runs; its status and resolution do not. */
    public void refresh(UUID id, Break b) {
        jdbc.sql("UPDATE breaks SET ledger_amount_minor = :la, settlement_amount_minor = :sa, currency = :c, "
                        + "detail = :d, updated_at = now() WHERE break_id = :id")
                .param("la", b.ledgerAmountMinor()).param("sa", b.settlementAmountMinor()).param("c", b.currency())
                .param("d", b.detail()).param("id", id).update();
    }

    public void setStatus(UUID id, String status, String resolution, String resolvedBy) {
        boolean resolved = "RESOLVED".equals(status);
        jdbc.sql("UPDATE breaks SET status = :s, resolution = CASE WHEN :res THEN :r ELSE NULL END, "
                        + "resolved_by = CASE WHEN :res THEN :by ELSE NULL END, "
                        + "resolved_at = CASE WHEN :res THEN now() ELSE NULL END, updated_at = now() "
                        + "WHERE break_id = :id")
                .param("s", status).param("res", resolved).param("r", resolution).param("by", resolvedBy)
                .param("id", id).update();
    }

    public void addEvent(UUID breakId, String from, String to, String actor, String note) {
        jdbc.sql("INSERT INTO break_events (break_id, from_status, to_status, actor, note) VALUES (:b, :f, :t, :a, :n)")
                .param("b", breakId).param("f", from).param("t", to).param("a", actor).param("n", note).update();
    }

    public List<Event> events(UUID breakId) {
        return jdbc.sql("SELECT id, from_status, to_status, actor, note, at FROM break_events WHERE break_id = :b "
                        + "ORDER BY id").param("b", breakId)
                .query((rs, i) -> new Event(rs.getLong("id"), rs.getString("from_status"), rs.getString("to_status"),
                        rs.getString("actor"), rs.getString("note"),
                        instant(rs.getObject("at", OffsetDateTime.class)))).list();
    }

    public long countNotResolved(String type) {
        return jdbc.sql("SELECT count(*) FROM breaks WHERE type = :t AND status <> 'RESOLVED'").param("t", type)
                .query(Long.class).single();
    }
}
