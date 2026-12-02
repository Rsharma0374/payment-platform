package com.guardianservices.payments.fraud.rules;

import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class SanctionsRepository {

    public record Entry(long id, String name, String accountRef, boolean active) {
    }

    private final JdbcClient jdbc;

    public SanctionsRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public List<Entry> findActive() {
        return jdbc.sql("SELECT id, name, account_ref, active FROM sanctions_list WHERE active ORDER BY id")
                .query((rs, i) -> new Entry(rs.getLong("id"), rs.getString("name"), rs.getString("account_ref"),
                        rs.getBoolean("active"))).list();
    }

    public List<Entry> findAll() {
        return jdbc.sql("SELECT id, name, account_ref, active FROM sanctions_list ORDER BY id")
                .query((rs, i) -> new Entry(rs.getLong("id"), rs.getString("name"), rs.getString("account_ref"),
                        rs.getBoolean("active"))).list();
    }

    public java.util.Optional<Entry> findById(long id) {
        return jdbc.sql("SELECT id, name, account_ref, active FROM sanctions_list WHERE id = :id").param("id", id)
                .query((rs, i) -> new Entry(rs.getLong("id"), rs.getString("name"), rs.getString("account_ref"),
                        rs.getBoolean("active"))).optional();
    }

    public long insert(String name, String accountRef, String addedBy) {
        return jdbc.sql("INSERT INTO sanctions_list (name, account_ref, added_by) VALUES (:n, :a, :by) RETURNING id")
                .param("n", name).param("a", accountRef).param("by", addedBy).query(Long.class).single();
    }

    /** Soft delete: the entry stays for the record but no longer matches. */
    public boolean deactivate(long id) {
        return jdbc.sql("UPDATE sanctions_list SET active = FALSE WHERE id = :id AND active").param("id", id)
                .update() == 1;
    }
}
