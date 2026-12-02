package com.guardianservices.payments.common.outbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.guardianservices.payments.common.events.EventEnvelope;
import com.guardianservices.payments.common.telemetry.CorrelationIdFilter;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Writes an event to the service's own {@code outbox} table. MANDATORY propagation: callers must
 * already be inside the business transaction so that write and event commit atomically.
 */
public class OutboxWriter {

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public OutboxWriter(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void write(String topic, String key, EventEnvelope event) {
        write(topic, key, event, event.eventId());
    }

    /**
     * Writes an outbox row whose id differs from the envelope's event id. Used to re-send a command: the envelope
     * (and so the commandId receivers de-duplicate on) is unchanged, but {@code outbox.event_id} must stay unique.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void write(String topic, String key, EventEnvelope event, java.util.UUID outboxEventId) {
        try {
            String payload = mapper.writeValueAsString(event);
            Map<String, String> meta = new java.util.LinkedHashMap<>();
            meta.put("correlationId", String.valueOf(event.correlationId()));
            meta.put("type", event.type());
            meta.put("producer", event.producer());
            // the relay publishes from another thread; this lets it continue the trace of the request / message that
            // produced the event (empty, hence omitted, when no OpenTelemetry agent is attached)
            io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator.getInstance()
                    .inject(io.opentelemetry.context.Context.current(), meta, Map::put);
            String headers = mapper.writeValueAsString(meta);
            jdbc.update("INSERT INTO outbox (event_id, topic, key, payload, headers) "
                    + "VALUES (?, ?, ?, ?::jsonb, ?::jsonb)",
                    outboxEventId, topic, key, payload, headers);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialise event " + event.eventId(), e);
        }
    }

    /** Correlation id of the current request/message, if any. */
    public static String currentCorrelationId() {
        return org.slf4j.MDC.get(CorrelationIdFilter.MDC_KEY);
    }
}
