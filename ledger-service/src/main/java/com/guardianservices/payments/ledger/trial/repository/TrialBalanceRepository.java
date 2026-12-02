package com.guardianservices.payments.ledger.trial.repository;

import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class TrialBalanceRepository {

    /** Per-currency aggregates; the long[] layouts are documented on each method. */
    private final JdbcClient jdbc;

    public TrialBalanceRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** currency -> {account count, SUM(posted_balance), SUM(posted_balance) of CUSTOMER accounts, SUM(held_balance)} */
    public Map<String, long[]> accountTotals() {
        return totals("SELECT currency, count(*), COALESCE(SUM(posted_balance), 0), "
                + "COALESCE(SUM(posted_balance) FILTER (WHERE type = 'CUSTOMER'), 0), COALESCE(SUM(held_balance), 0) "
                + "FROM accounts GROUP BY currency", 4);
    }

    /** currency -> {SUM(DR), SUM(CR)} over every posting */
    public Map<String, long[]> postingTotals() {
        return totals("SELECT currency, COALESCE(SUM(amount_minor) FILTER (WHERE direction = 'DR'), 0), "
                + "COALESCE(SUM(amount_minor) FILTER (WHERE direction = 'CR'), 0) FROM postings GROUP BY currency", 2);
    }

    /** currency -> {SUM(amount) of ACTIVE holds} */
    public Map<String, long[]> activeHoldTotals() {
        return totals("SELECT currency, COALESCE(SUM(amount_minor), 0) FROM holds WHERE status = 'ACTIVE' "
                + "GROUP BY currency", 1);
    }

    public long postedBalance(String accountId) {
        return jdbc.sql("SELECT posted_balance FROM accounts WHERE account_id = :a").param("a", accountId)
                .query(Long.class).optional().orElse(0L);
    }

    private Map<String, long[]> totals(String sql, int columns) {
        Map<String, long[]> out = new LinkedHashMap<>();
        jdbc.sql(sql).query(rs -> {
            long[] values = new long[columns];
            for (int i = 0; i < columns; i++) {
                values[i] = rs.getLong(i + 2);
            }
            out.put(rs.getString(1).trim(), values);
        });
        return out;
    }
}
