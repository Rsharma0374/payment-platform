package com.guardianservices.payments.api.transfer.repository;

import com.guardianservices.payments.api.transfer.TransferRow;
import com.guardianservices.payments.api.transfer.TransferStatus;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class TransferRepository {

    private static final RowMapper<TransferRow> MAPPER = (rs, i) -> new TransferRow(
            rs.getObject("transfer_id", UUID.class), rs.getString("end_to_end_id"), rs.getString("debtor_account"),
            rs.getString("creditor_account"), rs.getLong("amount_minor"), rs.getString("currency"),
            rs.getString("remittance_info"), TransferStatus.valueOf(rs.getString("status")),
            rs.getString("status_reason"), rs.getString("maker_user_id"), rs.getString("owner_ref"),
            rs.getString("owner_check"), rs.getString("correlation_id"), instant(rs.getObject("expires_at",
                    OffsetDateTime.class)), instant(rs.getObject("created_at", OffsetDateTime.class)),
            instant(rs.getObject("updated_at", OffsetDateTime.class)), rs.getLong("version"));

    private final JdbcClient jdbc;

    public TransferRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    private static Instant instant(OffsetDateTime t) {
        return t == null ? null : t.toInstant();
    }

    private static OffsetDateTime utc(Instant t) {
        return t == null ? null : OffsetDateTime.ofInstant(t, ZoneOffset.UTC);
    }

    /** @throws org.springframework.dao.DuplicateKeyException for a reused (maker, endToEndId) */
    public void insert(TransferRow t) {
        jdbc.sql("INSERT INTO transfers (transfer_id, end_to_end_id, debtor_account, creditor_account, amount_minor, "
                        + "currency, remittance_info, status, maker_user_id, owner_ref, owner_check, correlation_id, "
                        + "expires_at) VALUES (:id, :e2e, :dr, :cr, :amt, :ccy, :rem, :st, :maker, :owner, :oc, :corr, :exp)")
                .param("id", t.transferId()).param("e2e", t.endToEndId()).param("dr", t.debtorAccount())
                .param("cr", t.creditorAccount()).param("amt", t.amountMinor()).param("ccy", t.currency())
                .param("rem", t.remittanceInfo()).param("st", t.status().name()).param("maker", t.makerUserId())
                .param("owner", t.ownerRef()).param("oc", t.ownerCheck()).param("corr", t.correlationId())
                .param("exp", utc(t.expiresAt())).update();
    }

    public Optional<TransferRow> find(UUID id) {
        return jdbc.sql("SELECT * FROM transfers WHERE transfer_id = :id").param("id", id).query(MAPPER).optional();
    }

    public Optional<TransferRow> findForUpdate(UUID id) {
        return jdbc.sql("SELECT * FROM transfers WHERE transfer_id = :id FOR UPDATE")
                .param("id", id).query(MAPPER).optional();
    }

    public void updateStatus(UUID id, TransferStatus status, String reason) {
        jdbc.sql("UPDATE transfers SET status = :s, status_reason = :r, version = version + 1, updated_at = now() "
                        + "WHERE transfer_id = :id")
                .param("s", status.name()).param("r", reason).param("id", id).update();
    }

    /** @param maker restrict to one maker (owner scoping), or null for all */
    public List<TransferRow> search(String maker, TransferStatus status, Instant from, Instant toExclusive,
                                    int limit, int offset) {
        return jdbc.sql("SELECT * FROM transfers "
                        + "WHERE (CAST(:maker AS TEXT) IS NULL OR maker_user_id = CAST(:maker AS TEXT)) "
                        + "AND (CAST(:status AS TEXT) IS NULL OR status = CAST(:status AS TEXT)) "
                        + "AND (CAST(:from AS TIMESTAMPTZ) IS NULL OR created_at >= CAST(:from AS TIMESTAMPTZ)) "
                        + "AND (CAST(:to AS TIMESTAMPTZ) IS NULL OR created_at < CAST(:to AS TIMESTAMPTZ)) "
                        + "ORDER BY created_at DESC, transfer_id LIMIT :lim OFFSET :off")
                .param("maker", maker).param("status", status == null ? null : status.name())
                .param("from", utc(from)).param("to", utc(toExclusive)).param("lim", limit).param("off", offset)
                .query(MAPPER).list();
    }

    /** Pending approvals whose window has elapsed, locked so concurrent instances do not double-expire. */
    public List<UUID> lockExpiredPending(int limit) {
        return jdbc.sql("SELECT transfer_id FROM transfers WHERE status = 'PENDING_APPROVAL' AND expires_at < now() "
                        + "ORDER BY expires_at LIMIT :n FOR UPDATE SKIP LOCKED")
                .param("n", limit).query((rs, i) -> rs.getObject("transfer_id", UUID.class)).list();
    }
}
