package com.guardianservices.payments.common.audit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.guardianservices.payments.common.events.EventEnvelope;
import com.guardianservices.payments.common.events.Topics;
import com.guardianservices.payments.common.outbox.OutboxWriter;
import com.guardianservices.payments.common.telemetry.CorrelationIdFilter;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.slf4j.MDC;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * Hash-chained audit log (SECURITY A7, ADR-0009): each row stores {@code sha256(prevHash + canonicalRow)}.
 * Appends are serialised with a transaction-level advisory lock so the chain stays linear under concurrency.
 */
public class AuditService {

    public static final String GENESIS = "0".repeat(64);
    private static final long CHAIN_LOCK = 0x50415950L; // "PAYP"

    private final JdbcClient jdbc;
    private final ObjectMapper mapper;
    private final OutboxWriter outbox;
    private final java.util.List<String> trustedProxies;
    private final String service;

    public AuditService(JdbcClient jdbc, ObjectMapper mapper, OutboxWriter outbox,
                        com.guardianservices.payments.common.security.PaymentsSecurityProperties security,
                        String service) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.outbox = outbox;
        this.trustedProxies = security.trustedProxies();
        this.service = service;
    }

    /** Canonical form of one audit row; shared by writing and verification so they cannot drift. */
    static String canonicalRow(long id, String actor, String action, String resourceType, String resourceId,
                               Instant occurredAt, String clientIp, String correlationId, JsonNode before,
                               JsonNode after, ObjectMapper mapper) {
        ObjectNode row = mapper.createObjectNode();
        row.put("id", id);
        row.put("actor", actor);
        row.put("action", action);
        row.put("resourceType", resourceType);
        row.put("resourceId", resourceId);
        row.put("occurredAt", occurredAt.toString());
        row.put("clientIp", clientIp);
        row.put("correlationId", correlationId);
        row.set("before", before == null ? mapper.nullNode() : before);
        row.set("after", after == null ? mapper.nullNode() : after);
        return CanonicalJson.of(row);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void record(String actor, String action, String resourceType, String resourceId,
                       JsonNode before, JsonNode after) {
        jdbc.sql("SELECT pg_advisory_xact_lock(:k)").param("k", CHAIN_LOCK).query().listOfRows();
        String prev = jdbc.sql("SELECT row_hash FROM audit_log ORDER BY id DESC LIMIT 1")
                .query(String.class).optional().orElse(GENESIS);
        long id = jdbc.sql("SELECT nextval(pg_get_serial_sequence('audit_log', 'id'))").query(Long.class).single();
        Instant occurredAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
        String ip = clientIp();
        String correlation = MDC.get(CorrelationIdFilter.MDC_KEY);
        String hash = CanonicalJson.sha256Hex(prev + canonicalRow(id, actor, action, resourceType, resourceId,
                occurredAt, ip, correlation, before, after, mapper));

        jdbc.sql("INSERT INTO audit_log (id, actor, action, resource_type, resource_id, occurred_at, client_ip, "
                        + "correlation_id, before_state, after_state, prev_hash, row_hash) VALUES (:id, :actor, :action, "
                        + ":rt, :rid, :at, :ip, :corr, CAST(:before AS jsonb), CAST(:after AS jsonb), :prev, :hash)")
                .param("id", id).param("actor", actor).param("action", action).param("rt", resourceType)
                .param("rid", resourceId).param("at", java.time.OffsetDateTime.ofInstant(occurredAt,
                        java.time.ZoneOffset.UTC)).param("ip", ip).param("corr", correlation)
                .param("before", before == null ? null : CanonicalJson.of(before))
                .param("after", after == null ? null : CanonicalJson.of(after))
                .param("prev", prev).param("hash", hash).update();

        if (outbox != null) {
            ObjectNode payload = mapper.createObjectNode();
            payload.put("auditId", id).put("action", action).put("actor", actor).put("resourceType", resourceType)
                    .put("resourceId", resourceId).put("rowHash", hash);
            outbox.write(Topics.AUDIT, resourceId, EventEnvelope.of("AuditRecorded", service, correlation, null, null,
                    "TRANSFER".equals(resourceType) ? resourceId : null, payload));
        }
    }

    /** The TCP peer, or Kong's {@code X-Real-IP} when the peer is a trusted proxy; never {@code X-Forwarded-For}. */
    private String clientIp() {
        RequestAttributes attrs = RequestContextHolder.getRequestAttributes();
        return attrs instanceof ServletRequestAttributes sra
                ? com.guardianservices.payments.common.security.ClientIp.resolve(sra.getRequest(), trustedProxies) : null;
    }
}
