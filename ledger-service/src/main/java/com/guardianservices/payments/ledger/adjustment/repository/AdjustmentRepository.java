package com.guardianservices.payments.ledger.adjustment.repository;

import com.guardianservices.payments.ledger.adjustment.dto.AdjustmentResponse;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class AdjustmentRepository {

    private static final RowMapper<AdjustmentResponse> MAPPER = (rs, i) -> new AdjustmentResponse(
            rs.getString("adjustment_id"), rs.getString("debit_account"), rs.getString("credit_account"),
            rs.getLong("amount_minor"), rs.getString("currency"), rs.getString("reason"), rs.getString("status"),
            rs.getString("requested_by"), rs.getString("decided_by"), rs.getString("entry_id"));

    private final JdbcClient jdbc;

    public AdjustmentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(UUID id, String debit, String credit, long amount, String currency, String reason,
                       String requestedBy) {
        jdbc.sql("INSERT INTO adjustments (adjustment_id, debit_account, credit_account, amount_minor, currency, "
                        + "reason, status, requested_by) VALUES (:id, :d, :c, :a, :ccy, :r, 'PENDING', :by)")
                .param("id", id).param("d", debit).param("c", credit).param("a", amount).param("ccy", currency)
                .param("r", reason).param("by", requestedBy).update();
    }

    public Optional<AdjustmentResponse> find(UUID id) {
        return jdbc.sql("SELECT * FROM adjustments WHERE adjustment_id = :id").param("id", id)
                .query(MAPPER).optional();
    }

    public Optional<AdjustmentResponse> findForUpdate(UUID id) {
        return jdbc.sql("SELECT * FROM adjustments WHERE adjustment_id = :id FOR UPDATE").param("id", id)
                .query(MAPPER).optional();
    }

    public void decide(UUID id, String status, String decidedBy, UUID entryId) {
        jdbc.sql("UPDATE adjustments SET status = :s, decided_by = :by, entry_id = :e, decided_at = now() "
                        + "WHERE adjustment_id = :id")
                .param("s", status).param("by", decidedBy).param("e", entryId).param("id", id).update();
    }
}
