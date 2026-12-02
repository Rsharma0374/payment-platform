package com.guardianservices.payments.ledger.account.repository;

import com.guardianservices.payments.ledger.account.AccountRow;
import com.guardianservices.payments.ledger.account.AccountStatus;
import com.guardianservices.payments.ledger.account.AccountType;
import com.guardianservices.payments.ledger.account.OptimisticConflictException;
import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class AccountRepository {

    private static final RowMapper<AccountRow> MAPPER = (rs, i) -> new AccountRow(
            rs.getString("account_id"), rs.getString("owner_ref"), rs.getString("currency"),
            AccountType.valueOf(rs.getString("type")), AccountStatus.valueOf(rs.getString("status")),
            rs.getLong("posted_balance"), rs.getLong("held_balance"), rs.getLong("version"));

    private final JdbcClient jdbc;

    public AccountRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<AccountRow> find(String accountId) {
        return jdbc.sql("SELECT * FROM accounts WHERE account_id = :id")
                .param("id", accountId).query(MAPPER).optional();
    }

    /** Pessimistic lock, used for hot SETTLEMENT accounts to avoid optimistic retry storms. */
    public Optional<AccountRow> lockForUpdate(String accountId) {
        return jdbc.sql("SELECT * FROM accounts WHERE account_id = :id FOR NO KEY UPDATE")
                .param("id", accountId).query(MAPPER).optional();
    }

    /** @return false when the account id already exists */
    public boolean insert(String accountId, String ownerRef, String currency, AccountType type) {
        try {
            jdbc.sql("INSERT INTO accounts (account_id, owner_ref, currency, type, status) "
                            + "VALUES (:id, :owner, :ccy, :type, 'ACTIVE')")
                    .param("id", accountId).param("owner", ownerRef).param("ccy", currency)
                    .param("type", type.name()).update();
            return true;
        } catch (DuplicateKeyException e) {
            return false;
        }
    }

    /**
     * Applies balance deltas guarded by the version read earlier. Zero rows updated means someone else
     * changed the account first: {@link OptimisticConflictException}.
     */
    public void applyDelta(AccountRow before, long postedDelta, long heldDelta) {
        int rows = jdbc.sql("UPDATE accounts SET posted_balance = posted_balance + :p, "
                        + "held_balance = held_balance + :h, version = version + 1, updated_at = now() "
                        + "WHERE account_id = :id AND version = :v")
                .param("p", postedDelta).param("h", heldDelta)
                .param("id", before.accountId()).param("v", before.version()).update();
        if (rows == 0) {
            throw new OptimisticConflictException("Account " + before.accountId() + " changed concurrently");
        }
    }
}
