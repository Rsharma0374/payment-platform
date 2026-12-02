package com.guardianservices.payments.fraud.admin;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.guardianservices.payments.fraud.admin.dto.ChangeResponse;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class AdminChangeRepository {

    /** A change row including the rule version it was based on (not exposed in the API response). */
    public record Row(ChangeResponse change, Long baseVersion) {
    }

    private static final String COLS = "change_id, target, operation, subject, proposed::text AS proposed, "
            + "before_state::text AS before_state, after_state::text AS after_state, base_version, reason, status, "
            + "requested_by, decided_by, created_at, decided_at";

    private final JdbcClient jdbc;
    private final ObjectMapper mapper;
    private final RowMapper<Row> rowMapper;

    public AdminChangeRepository(JdbcClient jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.rowMapper = (rs, i) -> new Row(new ChangeResponse(rs.getString("change_id"), rs.getString("target"),
                rs.getString("operation"), rs.getString("subject"), tree(rs.getString("proposed")),
                tree(rs.getString("before_state")), tree(rs.getString("after_state")), rs.getString("reason"),
                rs.getString("status"), rs.getString("requested_by"), rs.getString("decided_by"),
                instant(rs.getObject("created_at", OffsetDateTime.class)),
                instant(rs.getObject("decided_at", OffsetDateTime.class))), (Long) rs.getObject("base_version"));
    }

    private static Instant instant(OffsetDateTime t) {
        return t == null ? null : t.toInstant();
    }

    private JsonNode tree(String json) {
        try {
            return json == null ? null : mapper.readTree(json);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Corrupt admin change JSON", e);
        }
    }

    public void insert(UUID id, String target, String operation, String subject, JsonNode proposed, JsonNode before,
                       JsonNode after, Long baseVersion, String reason, String requestedBy) {
        jdbc.sql("INSERT INTO admin_changes (change_id, target, operation, subject, proposed, before_state, "
                        + "after_state, base_version, reason, status, requested_by) VALUES (:id, :tg, :op, :sub, "
                        + "CAST(:p AS jsonb), CAST(:b AS jsonb), CAST(:a AS jsonb), :v, :r, 'PENDING', :by)")
                .param("id", id).param("tg", target).param("op", operation).param("sub", subject)
                .param("p", proposed.toString()).param("b", before == null ? null : before.toString())
                .param("a", after == null ? null : after.toString()).param("v", baseVersion).param("r", reason)
                .param("by", requestedBy).update();
    }

    public Optional<Row> findForUpdate(UUID id) {
        return jdbc.sql("SELECT " + COLS + " FROM admin_changes WHERE change_id = :id FOR UPDATE")
                .param("id", id).query(rowMapper).optional();
    }

    public Optional<Row> find(UUID id) {
        return jdbc.sql("SELECT " + COLS + " FROM admin_changes WHERE change_id = :id").param("id", id)
                .query(rowMapper).optional();
    }

    public List<ChangeResponse> list(String status, int limit) {
        return jdbc.sql("SELECT " + COLS + " FROM admin_changes WHERE (CAST(:s AS TEXT) IS NULL OR status = CAST(:s AS TEXT)) "
                        + "ORDER BY created_at DESC LIMIT :n")
                .param("s", status).param("n", limit).query(rowMapper).list().stream().map(Row::change).toList();
    }

    public void decide(UUID id, String status, String decidedBy, JsonNode after) {
        jdbc.sql("UPDATE admin_changes SET status = :s, decided_by = :by, decided_at = now(), "
                        + "after_state = COALESCE(CAST(:a AS jsonb), after_state) WHERE change_id = :id")
                .param("s", status).param("by", decidedBy).param("a", after == null ? null : after.toString())
                .param("id", id).update();
    }
}
