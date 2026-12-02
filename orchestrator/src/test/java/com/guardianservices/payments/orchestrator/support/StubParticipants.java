package com.guardianservices.payments.orchestrator.support;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.guardianservices.payments.common.events.EventEnvelope;
import com.guardianservices.payments.common.events.Topics;
import com.guardianservices.payments.common.ids.Ids;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;

/**
 * Stands in for the ledger and fraud services: consumes their command topics from the beginning (so commands that
 * queued while it was "down" are handled when it comes up) and answers each on {@code payments.saga.replies}.
 * A creditor account of {@code ACC-9999} makes CreditAccount fail; a debtor of {@code ACC-0666} gets held by fraud.
 */
public final class StubParticipants implements AutoCloseable {

    private final String bootstrap;
    private final ObjectMapper mapper;
    private final AtomicBoolean running = new AtomicBoolean();
    private Thread thread;

    public StubParticipants(String bootstrap, ObjectMapper mapper) {
        this.bootstrap = bootstrap;
        this.mapper = mapper;
    }

    public void start() {
        running.set(true);
        thread = new Thread(this::loop, "stub-participants");
        thread.setDaemon(true);
        thread.start();
    }

    @Override
    public void close() {
        running.set(false);
        if (thread != null) {
            try {
                thread.join(10_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void loop() {
        Properties c = new Properties();
        c.put("bootstrap.servers", bootstrap);
        c.put("key.deserializer", StringDeserializer.class.getName());
        c.put("value.deserializer", StringDeserializer.class.getName());
        c.put("group.id", "stub-" + UUID.randomUUID());
        c.put("auto.offset.reset", "earliest");
        Properties p = new Properties();
        p.put("bootstrap.servers", bootstrap);
        p.put("key.serializer", StringSerializer.class.getName());
        p.put("value.serializer", StringSerializer.class.getName());
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(c);
             KafkaProducer<String, String> producer = new KafkaProducer<>(p)) {
            consumer.subscribe(List.of(Topics.SAGA_COMMANDS_LEDGER, Topics.SAGA_COMMANDS_FRAUD));
            while (running.get()) {
                for (ConsumerRecord<String, String> r : consumer.poll(Duration.ofMillis(200))) {
                    EventEnvelope cmd = mapper.readValue(r.value(), EventEnvelope.class);
                    EventEnvelope reply = answer(cmd);
                    producer.send(new ProducerRecord<>(Topics.SAGA_REPLIES, cmd.transferId(),
                            mapper.writeValueAsString(reply)));
                }
            }
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private EventEnvelope answer(EventEnvelope cmd) {
        ObjectNode payload = mapper.createObjectNode().put("commandId", cmd.eventId().toString());
        String type;
        switch (cmd.type()) {
            case "HoldFunds" -> type = "FundsHeld";
            case "ScreenTransfer" -> type = "ACC-0666".equals(cmd.payload().get("debtorAccount").asText())
                    ? "ScreeningHeld" : "ScreeningApproved";
            case "CaptureHold" -> type = "HoldCaptured";
            case "CreditAccount" -> {
                boolean fail = "ACC-9999".equals(cmd.payload().get("accountId").asText());
                type = fail ? "CreditFailed" : "AccountCredited";
                if (fail) {
                    payload.put("reason", "ACCOUNT_NOT_FOUND");
                }
            }
            case "ReleaseHold" -> type = "HoldReleased";
            case "ReverseCapture" -> type = "CaptureReversed";
            default -> throw new IllegalStateException("Unexpected command " + cmd.type());
        }
        return new EventEnvelope(Ids.newId(), type, 1, Instant.now(), cmd.correlationId(), cmd.eventId().toString(),
                // claim the real participant: the orchestrator's ProducerPolicy refuses replies from anyone else
                cmd.sagaId(), cmd.transferId(), "ScreenTransfer".equals(cmd.type()) ? "fraud-screening" : "ledger-service",
                payload);
    }
}
