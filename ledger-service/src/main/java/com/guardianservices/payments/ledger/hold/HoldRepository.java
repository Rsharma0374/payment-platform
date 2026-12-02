package com.guardianservices.payments.ledger.hold;

import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class HoldRepository {

    private static final RowMapper<HoldRow> MAPPER = (rs, i) -> new HoldRow(
            rs.getString("hold_id"), rs.getString("account_id"), rs.getLong("amount_minor"),
            rs.getString("currency"), rs.getString("transfer_id"), rs.getString("status"));

    private final JdbcClient jdbc;

    public HoldRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<HoldRow> findByTransferForUpdate(String transferId) {
        return jdbc.sql("SELECT * FROM holds WHERE transfer_id = :t ORDER BY created_at DESC LIMIT 1 FOR UPDATE")
                .param("t", transferId).query(MAPPER).optional();
    }

    public void insert(UUID holdId, String accountId, long amountMinor, String currency, String transferId) {
        jdbc.sql("INSERT INTO holds (hold_id, account_id, amount_minor, currency, transfer_id, status) "
                        + "VALUES (:id, :acc, :amt, :ccy, :t, 'ACTIVE')")
                .param("id", holdId).param("acc", accountId).param("amt", amountMinor)
                .param("ccy", currency).param("t", transferId).update();
    }

    public void resolve(String holdId, String newStatus) {
        jdbc.sql("UPDATE holds SET status = :s, resolved_at = now() WHERE hold_id = :id::uuid AND status = 'ACTIVE'")
                .param("s", newStatus).param("id", holdId).update();
    }
}
