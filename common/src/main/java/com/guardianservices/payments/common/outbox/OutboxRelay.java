package com.guardianservices.payments.common.outbox;

import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Polling transactional-outbox relay (ADR-004). Rows are claimed with {@code FOR UPDATE SKIP LOCKED}
 * so several instances are safe, published with the idempotent producer, then marked published.
 * Delivery is at-least-once; consumers de-duplicate on event id.
 */
@Slf4j
public class OutboxRelay {

    private static final int BATCH = 100;
    private static final long MIN_BACKOFF_MS = 200;
    private static final long MAX_BACKOFF_MS = 30_000;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final KafkaTemplate<String, String> kafka;
    private final AtomicLong pending = new AtomicLong();
    private final AtomicLong lagSeconds = new AtomicLong();
    private volatile long backoffMs;
    private volatile long notBefore;
    private final AtomicLong consecutiveFailures = new AtomicLong();

    public OutboxRelay(JdbcTemplate jdbc, TransactionTemplate tx, KafkaTemplate<String, String> kafka,
                       MeterRegistry registry) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.kafka = kafka;
        registry.gauge("outbox_pending", pending);
        registry.gauge("outbox_lag_seconds", lagSeconds);
    }

    @Scheduled(fixedDelayString = "${payments.outbox.poll-interval:200ms}")
    public void poll() {
        if (System.currentTimeMillis() < notBefore) {
            return;
        }
        try {
            Integer published = tx.execute(status -> publishBatch());
            backoffMs = 0;
            consecutiveFailures.set(0);
            refreshGauges();
            if (published != null && published > 0) {
                log.debug("Outbox relay published {} events", published);
            }
        } catch (RuntimeException e) {
            consecutiveFailures.incrementAndGet();
            backoffMs = backoffMs == 0 ? MIN_BACKOFF_MS : Math.min(backoffMs * 2, MAX_BACKOFF_MS);
            notBefore = System.currentTimeMillis() + backoffMs;
            log.warn("Outbox relay publish failed, backing off {} ms: {}", backoffMs, e.getMessage());
        }
    }

    private Integer publishBatch() {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, topic, key, payload::text AS payload, headers->>'traceparent' AS traceparent FROM outbox "
                        + "WHERE published_at IS NULL ORDER BY id LIMIT ? FOR UPDATE SKIP LOCKED", BATCH);
        // Pipelined: every send is issued before any ack is awaited, so a batch costs one round trip rather than one per
        // row. The idempotent producer keeps per-partition order; a failure rolls the whole batch back and it is re-sent
        // (at-least-once, as before: consumers de-duplicate).
        List<java.util.concurrent.Future<?>> acks = new java.util.ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            ProducerRecord<String, String> record = new ProducerRecord<>(
                    (String) row.get("topic"), (String) row.get("key"), (String) row.get("payload"));
            record.headers().add("outbox-id", String.valueOf(row.get("id")).getBytes(StandardCharsets.UTF_8));
            acks.add(sendInTrace(record, (String) row.get("traceparent")));
        }
        try {
            for (java.util.concurrent.Future<?> ack : acks) {
                ack.get(10, TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while publishing outbox rows", e);
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
            throw new IllegalStateException("Kafka publish failed: " + e.getMessage(), e);
        }
        if (!rows.isEmpty()) {
            jdbc.update("UPDATE outbox SET published_at = now() WHERE id = ANY (?)",
                    ps -> ps.setArray(1, ps.getConnection().createArrayOf("bigint",
                            rows.stream().map(r -> r.get("id")).toArray())));
        }
        return rows.size();
    }

    /** Sends with the originating trace current, so the agent's Kafka instrumentation links the hop to that trace. */
    private java.util.concurrent.Future<?> sendInTrace(ProducerRecord<String, String> record, String traceparent) {
        if (traceparent == null) {
            return kafka.send(record);
        }
        io.opentelemetry.context.Context origin = io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator
                .getInstance().extract(io.opentelemetry.context.Context.root(), Map.of("traceparent", traceparent),
                        TRACEPARENT);
        try (io.opentelemetry.context.Scope ignored = origin.makeCurrent()) {
            return kafka.send(record);
        }
    }

    private static final io.opentelemetry.context.propagation.TextMapGetter<Map<String, String>> TRACEPARENT =
            new io.opentelemetry.context.propagation.TextMapGetter<>() {
                @Override
                public Iterable<String> keys(Map<String, String> carrier) {
                    return carrier.keySet();
                }

                @Override
                public String get(Map<String, String> carrier, String key) {
                    return carrier == null ? null : carrier.get(key);
                }
            };

    /** True while publishing is failing and the relay is backing off; the outbox keeps buffering meanwhile. */
    public boolean isDegraded() {
        return consecutiveFailures.get() > 0;
    }

    public long consecutiveFailures() {
        return consecutiveFailures.get();
    }

    private void refreshGauges() {
        Long count = jdbc.queryForObject("SELECT count(*) FROM outbox WHERE published_at IS NULL", Long.class);
        pending.set(count == null ? 0 : count);
        Long lag = jdbc.queryForObject("SELECT COALESCE(EXTRACT(EPOCH FROM (now() - min(created_at)))::bigint, 0) "
                + "FROM outbox WHERE published_at IS NULL", Long.class);
        lagSeconds.set(lag == null ? 0 : lag);
    }
}
