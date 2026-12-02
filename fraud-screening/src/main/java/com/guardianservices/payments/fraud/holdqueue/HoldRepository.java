package com.guardianservices.payments.fraud.holdqueue;

import com.guardianservices.payments.common.events.EventEnvelope;
import com.guardianservices.payments.fraud.rules.ScreeningContext;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class HoldRepository {

    private static final String COLUMNS = "hold_id, transfer_id, command_id, saga_id, correlation_id, maker_user_id, "
            + "debtor_account, creditor_account, amount_minor, currency, status, reason, created_at, resolved_by, "
            + "resolved_at, resolution";

    private static final RowMapper<HoldRow> MAPPER = (rs, i) -> new HoldRow(rs.getObject("hold_id", UUID.class),
            rs.getString("transfer_id"), rs.getObject("command_id", UUID.class), rs.getString("saga_id"),
            rs.getString("correlation_id"), rs.getString("maker_user_id"), rs.getString("debtor_account"),
            rs.getString("creditor_account"), rs.getLong("amount_minor"), rs.getString("currency"),
            rs.getString("status"), rs.getString("reason"), instant(rs.getObject("created_at", OffsetDateTime.class)),
            rs.getString("resolved_by"), instant(rs.getObject("resolved_at", OffsetDateTime.class)),
            rs.getString("resolution"));

    private final JdbcClient jdbc;

    public HoldRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    private static Instant instant(OffsetDateTime t) {
        return t == null ? null : t.toInstant();
    }

    public void insert(UUID holdId, EventEnvelope cmd, ScreeningContext ctx, UUID decisionId, String reason) {
        jdbc.sql("INSERT INTO holds (hold_id, transfer_id, command_id, saga_id, correlation_id, maker_user_id, "
                        + "debtor_account, creditor_account, amount_minor, currency, status, reason, decision_id) "
                        + "VALUES (:id, :t, :cmd, :saga, :corr, :maker, :dr, :cr, :amt, :ccy, 'OPEN', :reason, :dec)")
                .param("id", holdId).param("t", UUID.fromString(ctx.transferId())).param("cmd", cmd.eventId())
                .param("saga", cmd.sagaId()).param("corr", cmd.correlationId()).param("maker", ctx.makerUserId())
                .param("dr", ctx.debtorAccount()).param("cr", ctx.creditorAccount()).param("amt", ctx.amountMinor())
                .param("ccy", ctx.currency()).param("reason", reason).param("dec", decisionId).update();
    }

    public Optional<HoldRow> find(UUID id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM holds WHERE hold_id = :id").param("id", id).query(MAPPER)
                .optional();
    }

    public Optional<HoldRow> findForUpdate(UUID id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM holds WHERE hold_id = :id FOR UPDATE").param("id", id)
                .query(MAPPER).optional();
    }

    public List<HoldRow> list(String status, int limit, int offset) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM holds WHERE (CAST(:s AS TEXT) IS NULL OR status = CAST(:s AS TEXT)) "
                        + "ORDER BY created_at, hold_id LIMIT :n OFFSET :o")
                .param("s", status).param("n", limit).param("o", offset).query(MAPPER).list();
    }

    public void resolve(UUID id, String status, String by, String resolution) {
        jdbc.sql("UPDATE holds SET status = :s, resolved_by = :by, resolved_at = now(), resolution = :r "
                        + "WHERE hold_id = :id")
                .param("s", status).param("by", by).param("r", resolution).param("id", id).update();
    }
}
