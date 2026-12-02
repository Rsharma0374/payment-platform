package com.guardianservices.payments.common.audit;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.OffsetDateTime;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** Walks the chain from the first row and reports the first broken link. */
public class AuditVerifier {

    private static final int BATCH = 500;

    public record Result(boolean valid, long rowsChecked, Long firstBrokenId, String reason) {
    }

    private record Row(long id, String actor, String action, String resourceType, String resourceId,
                       OffsetDateTime occurredAt, String clientIp, String correlationId, String before,
                       String after, String prevHash, String rowHash) {
    }

    private final JdbcClient jdbc;
    private final ObjectMapper mapper;

    public AuditVerifier(JdbcClient jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Result verify() {
        long afterId = 0;
        long checked = 0;
        String expectedPrev = AuditService.GENESIS;
        while (true) {
            List<Row> batch = jdbc.sql("SELECT id, actor, action, resource_type, resource_id, occurred_at, client_ip, "
                            + "correlation_id, before_state::text AS before_state, after_state::text AS after_state, "
                            + "prev_hash, row_hash FROM audit_log WHERE id > :after ORDER BY id LIMIT :n")
                    .param("after", afterId).param("n", BATCH)
                    .query((rs, i) -> new Row(rs.getLong("id"), rs.getString("actor"), rs.getString("action"),
                            rs.getString("resource_type"), rs.getString("resource_id"),
                            rs.getObject("occurred_at", OffsetDateTime.class), rs.getString("client_ip"),
                            rs.getString("correlation_id"), rs.getString("before_state"),
                            rs.getString("after_state"), rs.getString("prev_hash"), rs.getString("row_hash")))
                    .list();
            if (batch.isEmpty()) {
                return new Result(true, checked, null, null);
            }
            for (Row r : batch) {
                if (!r.prevHash().equals(expectedPrev)) {
                    return new Result(false, checked, r.id(),
                            "Link broken: prev_hash does not match the previous row (row removed or reordered)");
                }
                String recomputed = CanonicalJson.sha256Hex(r.prevHash() + AuditService.canonicalRow(r.id(), r.actor(),
                        r.action(), r.resourceType(), r.resourceId(), r.occurredAt().toInstant(), r.clientIp(),
                        r.correlationId(), parse(r.before()), parse(r.after()), mapper));
                if (!recomputed.equals(r.rowHash())) {
                    return new Result(false, checked, r.id(), "Row content was altered after it was written");
                }
                expectedPrev = r.rowHash();
                afterId = r.id();
                checked++;
            }
        }
    }

    private JsonNode parse(String json) {
        try {
            return json == null ? null : mapper.readTree(json);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Unreadable audit JSON", e);
        }
    }
}
