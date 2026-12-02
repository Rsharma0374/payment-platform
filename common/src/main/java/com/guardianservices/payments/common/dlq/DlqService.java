package com.guardianservices.payments.common.dlq;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.guardianservices.payments.common.audit.AuditService;
import com.guardianservices.payments.common.errors.ErrorCode;
import com.guardianservices.payments.common.errors.PaymentsException;
import com.guardianservices.payments.common.events.EventEnvelope;
import com.guardianservices.payments.common.events.Topics;
import com.guardianservices.payments.common.outbox.OutboxWriter;
import com.guardianservices.payments.common.telemetry.Redactor;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.Header;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Inspect and replay dead letters (ARCHITECTURE section 7.4, SECURITY A10): an OPS action, audited, which re-validates
 * the schema of every message before it goes back to the original topic. Replay is safe to repeat because every
 * consumer de-duplicates on command / event id, and a message that fails again simply returns to the DLQ.
 */
@Slf4j
public class DlqService {

    private static final int MAX_BYTES = 64 * 1024;
    private static final int PREVIEW_CHARS = 300;

    private final DlqProperties props;
    private final KafkaProperties kafkaProperties;
    private final KafkaTemplate<String, String> kafka;
    private final ObjectMapper mapper;
    private final ObjectProvider<OutboxWriter> outbox;
    private final ObjectProvider<PlatformTransactionManager> txm;
    private final ObjectProvider<AuditService> chain;

    public DlqService(DlqProperties props, KafkaProperties kafkaProperties, KafkaTemplate<String, String> kafka,
                      ObjectMapper mapper, ObjectProvider<OutboxWriter> outbox,
                      ObjectProvider<PlatformTransactionManager> txm, ObjectProvider<AuditService> chain) {
        this.props = props;
        this.kafkaProperties = kafkaProperties;
        this.kafka = kafka;
        this.mapper = mapper;
        this.outbox = outbox;
        this.txm = txm;
        this.chain = chain;
    }

    private String dlqOf(String sourceTopic) {
        if (!props.topics().contains(sourceTopic)) {
            // not on this service's whitelist: indistinguishable from a topic that does not exist
            throw new PaymentsException(ErrorCode.NOT_FOUND, "Unknown topic");
        }
        return Topics.dlq(sourceTopic);
    }

    private KafkaConsumer<String, String> consumer() {
        Properties p = new Properties();
        p.putAll(kafkaProperties.buildConsumerProperties(null));
        p.put("enable.auto.commit", "false");
        p.put("allow.auto.create.topics", "false");
        p.put("isolation.level", "read_committed");
        p.put("max.poll.records", "100");
        p.remove("group.id");
        p.put("key.deserializer", "org.apache.kafka.common.serialization.StringDeserializer");
        p.put("value.deserializer", "org.apache.kafka.common.serialization.StringDeserializer");
        return new KafkaConsumer<>(p);
    }

    public DlqStats stats(String sourceTopic) {
        String dlq = dlqOf(sourceTopic);
        try (KafkaConsumer<String, String> c = consumer()) {
            List<PartitionInfo> infos = c.partitionsFor(dlq, Duration.ofSeconds(5));
            if (infos == null || infos.isEmpty()) {
                return new DlqStats(sourceTopic, dlq, 0, List.of());
            }
            List<TopicPartition> tps = infos.stream().map(i -> new TopicPartition(dlq, i.partition())).toList();
            Map<TopicPartition, Long> begin = c.beginningOffsets(tps);
            Map<TopicPartition, Long> end = c.endOffsets(tps);
            List<DlqStats.PartitionStats> parts = tps.stream()
                    .map(tp -> new DlqStats.PartitionStats(tp.partition(), begin.get(tp), end.get(tp))).toList();
            return new DlqStats(sourceTopic, dlq, parts.stream().mapToLong(p -> p.endOffset() - p.beginOffset()).sum(),
                    parts);
        }
    }

    public List<DlqRecord> peek(String sourceTopic, int partition, long fromOffset, int limit) {
        String dlq = dlqOf(sourceTopic);
        check(partition, fromOffset, limit, props.maxPeek());
        return read(dlq, partition, fromOffset, limit).stream().map(this::describe).toList();
    }

    public ReplayResult replay(String sourceTopic, int partition, long fromOffset, int count, String by) {
        String dlq = dlqOf(sourceTopic);
        check(partition, fromOffset, count, props.maxReplay());
        List<ConsumerRecord<String, String>> records = read(dlq, partition, fromOffset, count);
        List<ReplayResult.Rejected> rejected = new ArrayList<>();
        int replayed = 0;
        for (ConsumerRecord<String, String> r : records) {
            String problem = validate(r.value());
            if (problem != null) {
                rejected.add(new ReplayResult.Rejected(r.offset(), problem));
                continue;
            }
            ProducerRecord<String, String> out = new ProducerRecord<>(sourceTopic, null, r.key(), r.value());
            out.headers().add("x-replayed-by", by.getBytes(StandardCharsets.UTF_8));
            out.headers().add("x-replayed-from", (dlq + "/" + r.partition() + "/" + r.offset())
                    .getBytes(StandardCharsets.UTF_8));
            try {
                kafka.send(out).get(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new PaymentsException(ErrorCode.SERVICE_UNAVAILABLE, "Interrupted while replaying");
            } catch (ExecutionException | TimeoutException e) {
                throw new PaymentsException(ErrorCode.SERVICE_UNAVAILABLE,
                        "Kafka did not accept the replay; " + replayed + " message(s) were replayed before this");
            }
            replayed++;
        }
        ReplayResult result = new ReplayResult(sourceTopic, partition, fromOffset, records.size(), replayed, rejected);
        audit(by, result);
        return result;
    }

    /** Schema re-validation: a replayed message must still be a well-formed envelope this platform would accept. */
    String validate(String value) {
        if (value == null || value.isBlank()) {
            return "empty message";
        }
        if (value.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) {
            return "message larger than " + MAX_BYTES + " bytes";
        }
        try {
            EventEnvelope e = mapper.readValue(value, EventEnvelope.class);
            if (e.eventId() == null) {
                return "missing eventId";
            }
            if (e.type() == null || e.type().isBlank()) {
                return "missing type";
            }
            if (e.version() < 1) {
                return "unsupported version";
            }
            if (e.transferId() == null || e.transferId().isBlank()) {
                return "missing transferId";
            }
            JsonNode payload = e.payload();
            if (payload == null || !payload.isObject()) {
                return "payload must be a JSON object";
            }
            return null;
        } catch (JsonProcessingException ex) {
            return "not a valid event envelope";
        }
    }

    private List<ConsumerRecord<String, String>> read(String dlq, int partition, long fromOffset, int limit) {
        try (KafkaConsumer<String, String> c = consumer()) {
            List<PartitionInfo> infos = c.partitionsFor(dlq, Duration.ofSeconds(5));
            if (infos == null || infos.stream().noneMatch(i -> i.partition() == partition)) {
                throw new PaymentsException(ErrorCode.NOT_FOUND, "No such dead-letter partition");
            }
            TopicPartition tp = new TopicPartition(dlq, partition);
            c.assign(List.of(tp));
            long begin = c.beginningOffsets(List.of(tp)).get(tp);
            long end = c.endOffsets(List.of(tp)).get(tp);
            long from = Math.max(fromOffset, begin);
            c.seek(tp, from);
            List<ConsumerRecord<String, String>> out = new ArrayList<>();
            Instant deadline = Instant.now().plusSeconds(15);
            while (out.size() < limit && c.position(tp) < end && Instant.now().isBefore(deadline)) {
                for (ConsumerRecord<String, String> r : c.poll(Duration.ofMillis(300))) {
                    if (r.offset() < end && out.size() < limit) {
                        out.add(r);
                    }
                }
            }
            return out;
        }
    }

    private DlqRecord describe(ConsumerRecord<String, String> r) {
        String problem = validate(r.value());
        String value = r.value() == null ? "" : Redactor.redact(r.value());
        String preview = value.length() > PREVIEW_CHARS ? value.substring(0, PREVIEW_CHARS) + "..." : value;
        String exMessage = header(r, "kafka_dlt-exception-message");
        return new DlqRecord(r.partition(), r.offset(), r.key(), r.timestamp(), preview,
                header(r, "kafka_dlt-exception-fqcn"),
                exMessage == null ? null : Redactor.redact(exMessage.length() > 200 ? exMessage.substring(0, 200) : exMessage),
                problem == null, problem);
    }

    private static String header(ConsumerRecord<String, String> r, String name) {
        Header h = r.headers().lastHeader(name);
        return h == null ? null : new String(h.value(), StandardCharsets.UTF_8);
    }

    private static void check(int partition, long fromOffset, int count, int max) {
        if (partition < 0 || fromOffset < 0 || count < 1 || count > max) {
            throw new PaymentsException(ErrorCode.VALIDATION_FAILED,
                    "partition and fromOffset must not be negative and count must be between 1 and " + max);
        }
    }

    private void audit(String by, ReplayResult r) {
        log.info("DLQ replay by={} topic={} partition={} from={} read={} replayed={} rejected={}", by, r.sourceTopic(),
                r.partition(), r.fromOffset(), r.read(), r.replayed(), r.rejected().size());
        OutboxWriter writer = outbox.getIfAvailable();
        PlatformTransactionManager manager = txm.getIfAvailable();
        if (writer == null || manager == null) {
            return;
        }
        com.fasterxml.jackson.databind.node.ObjectNode detail = mapper.createObjectNode().put("by", by)
                .put("sourceTopic", r.sourceTopic()).put("partition", r.partition())
                .put("fromOffset", r.fromOffset()).put("read", r.read()).put("replayed", r.replayed())
                .put("rejected", r.rejected().size());
        new TransactionTemplate(manager).executeWithoutResult(status -> {
            writer.write(Topics.AUDIT, r.sourceTopic(),
                    EventEnvelope.of("DlqReplayed", "dlq-replay", null, null, null, "dlq", detail));
            // and the tamper-evident chain, where this service keeps one
            AuditService audit = chain.getIfAvailable();
            if (audit != null) {
                audit.record(by, "DLQ_REPLAYED", "DLQ", r.sourceTopic(), null, detail);
            }
        });
    }
}
