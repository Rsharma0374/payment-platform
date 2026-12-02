package com.guardianservices.payments.fraud.rules;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class RuleRepository {

    private final JdbcClient jdbc;
    private final RowMapper<RuleDef> mapper;

    public RuleRepository(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.mapper = (rs, i) -> {
            try {
                return new RuleDef(rs.getString("type"), json.readTree(rs.getString("params")),
                        Action.valueOf(rs.getString("action")), rs.getBoolean("enabled"), rs.getInt("priority"),
                        rs.getLong("version"));
            } catch (JsonProcessingException e) {
                throw new IllegalStateException("Corrupt rule params for " + rs.getString("type"), e);
            }
        };
    }

    /** Rules in evaluation order (priority, then type for a stable tie-break). */
    public List<RuleDef> findAllOrdered() {
        return jdbc.sql("SELECT type, params::text AS params, action, enabled, priority, version FROM rules "
                + "ORDER BY priority, type").query(mapper).list();
    }

    public Optional<RuleDef> findByType(String type) {
        return jdbc.sql("SELECT type, params::text AS params, action, enabled, priority, version FROM rules "
                + "WHERE type = :t").param("t", type).query(mapper).optional();
    }

    public Optional<RuleDef> findByTypeForUpdate(String type) {
        return jdbc.sql("SELECT type, params::text AS params, action, enabled, priority, version FROM rules "
                + "WHERE type = :t FOR UPDATE").param("t", type).query(mapper).optional();
    }

    public void update(String type, String paramsJson, Action action, boolean enabled, int priority, String by) {
        jdbc.sql("UPDATE rules SET params = CAST(:p AS jsonb), action = :a, enabled = :e, priority = :pr, "
                        + "version = version + 1, updated_by = :by, updated_at = now() WHERE type = :t")
                .param("p", paramsJson).param("a", action.name()).param("e", enabled).param("pr", priority)
                .param("by", by).param("t", type).update();
    }
}
