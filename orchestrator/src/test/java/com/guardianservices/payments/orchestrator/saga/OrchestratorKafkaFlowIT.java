package com.guardianservices.payments.orchestrator.saga;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import com.guardianservices.payments.common.events.EventEnvelope;
import com.guardianservices.payments.common.events.Topics;
import com.guardianservices.payments.common.ids.Ids;
import com.guardianservices.payments.orchestrator.replies.SagaReplyListener;
import com.guardianservices.payments.orchestrator.saga.repository.SagaRepository;
import com.guardianservices.payments.orchestrator.support.StubParticipants;
import com.guardianservices.payments.orchestrator.support.TestDatabase;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.function.Predicate;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/**
 * The real path end to end over Kafka with stub ledger/fraud participants: TransferAccepted -> saga -> commands ->
 * replies -> status events, plus the failure modes the README promises (ledger down then up, consumer restart).
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "payments.orchestrator.command-timeout=3s",
        "payments.orchestrator.sweep-interval=1s"})
class OrchestratorKafkaFlowIT {

    private static final int PORT = freePort();

    @Container
    static final GenericContainer<?> KAFKA = new GenericContainer<>(DockerImageName.parse("apache/kafka:3.9.0"))
            .withEnv(Map.ofEntries(
                    Map.entry("KAFKA_NODE_ID", "1"),
                    Map.entry("KAFKA_PROCESS_ROLES", "broker,controller"),
                    Map.entry("KAFKA_LISTENERS", "PLAINTEXT://:29092,CONTROLLER://:9093,EXTERNAL://:9092"),
                    Map.entry("KAFKA_ADVERTISED_LISTENERS", "PLAINTEXT://localhost:29092,EXTERNAL://localhost:" + PORT),
                    Map.entry("KAFKA_LISTENER_SECURITY_PROTOCOL_MAP",
                            "CONTROLLER:PLAINTEXT,PLAINTEXT:PLAINTEXT,EXTERNAL:PLAINTEXT"),
                    Map.entry("KAFKA_CONTROLLER_QUORUM_VOTERS", "1@localhost:9093"),
                    Map.entry("KAFKA_CONTROLLER_LISTENER_NAMES", "CONTROLLER"),
                    Map.entry("KAFKA_INTER_BROKER_LISTENER_NAME", "PLAINTEXT"),
                    Map.entry("KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR", "1"),
                    Map.entry("KAFKA_TRANSACTION_STATE_LOG_REPLICATION_FACTOR", "1"),
                    Map.entry("KAFKA_TRANSACTION_STATE_LOG_MIN_ISR", "1"),
                    Map.entry("KAFKA_GROUP_INITIAL_REBALANCE_DELAY_MS", "0"),
                    Map.entry("KAFKA_HEAP_OPTS", "-Xms128m -Xmx512m")))
            .withCreateContainerCmdModifier(cmd -> cmd.withHostConfig(new HostConfig().withPortBindings(
                    new PortBinding(Ports.Binding.bindPort(PORT), new ExposedPort(9092)))))
            .waitingFor(Wait.forLogMessage(".*Kafka Server started.*", 1).withStartupTimeout(Duration.ofSeconds(120)));

    private static int freePort() {
        try (java.net.ServerSocket socket = new java.net.ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestDatabase.register(registry);
        registry.add("spring.kafka.bootstrap-servers", () -> "localhost:" + PORT);
    }

    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired SagaRepository sagas;
    @Autowired KafkaListenerEndpointRegistry registry;

    private static final String BOOTSTRAP = "localhost:" + PORT;

    // ---------------------------------------------------------------------------------------- helpers

    private Properties props(boolean producer) {
        Properties p = new Properties();
        p.put("bootstrap.servers", BOOTSTRAP);
        if (producer) {
            p.put("key.serializer", StringSerializer.class.getName());
            p.put("value.serializer", StringSerializer.class.getName());
        } else {
            p.put("key.deserializer", StringDeserializer.class.getName());
            p.put("value.deserializer", StringDeserializer.class.getName());
            p.put("group.id", "test-" + UUID.randomUUID());
            p.put("auto.offset.reset", "earliest");
        }
        return p;
    }

    private void publishAccepted(String transferId, String debtor, String creditor) throws Exception {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("transferId", transferId);
        p.put("endToEndId", "E2E-" + transferId.substring(0, 8));
        p.put("debtorAccount", debtor);
        p.put("creditorAccount", creditor);
        p.put("amountMinor", 250_000);
        p.put("currency", "INR");
        p.put("makerUserId", "maker1");
        p.put("ownerCheck", "ENFORCE");
        EventEnvelope accepted = new EventEnvelope(Ids.newId(), "TransferAccepted", 1, Instant.now(), "corr-" + transferId,
                null, null, transferId, "payment-api", mapper.valueToTree(p));
        try (KafkaProducer<String, String> producer = new KafkaProducer<>(props(true))) {
            producer.send(new ProducerRecord<>(Topics.TRANSFER_EVENTS, transferId,
                    mapper.writeValueAsString(accepted))).get();
        }
    }

    /** Reads {@code topic} from the beginning until {@code done} accepts what was seen for this transfer. */
    private List<EventEnvelope> await(String topic, String transferId, Predicate<List<EventEnvelope>> done) {
        List<EventEnvelope> seen = new ArrayList<>();
        try (KafkaConsumer<String, String> c = new KafkaConsumer<>(props(false))) {
            c.subscribe(List.of(topic));
            Instant deadline = Instant.now().plusSeconds(90);
            while (Instant.now().isBefore(deadline)) {
                for (ConsumerRecord<String, String> r : c.poll(Duration.ofMillis(300))) {
                    if (transferId.equals(r.key())) {
                        seen.add(mapper.readValue(r.value(), EventEnvelope.class));
                    }
                }
                if (done.test(seen)) {
                    return seen;
                }
            }
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        throw new AssertionError("Timed out waiting on " + topic + "; saw " + seen.stream()
                .map(EventEnvelope::type).toList());
    }

    private static List<String> statuses(List<EventEnvelope> events) {
        return events.stream().map(e -> e.payload().get("status").asText()).toList();
    }

    private String sagaStatus(String transferId) {
        return sagas.findByTransfer(UUID.fromString(transferId)).map(s -> s.status().name()).orElse("NONE");
    }

    private void awaitSaga(String transferId, String status) throws InterruptedException {
        Instant deadline = Instant.now().plusSeconds(60);
        while (Instant.now().isBefore(deadline) && !status.equals(sagaStatus(transferId))) {
            Thread.sleep(200);
        }
        assertThat(sagaStatus(transferId)).isEqualTo(status);
    }

    // ---------------------------------------------------------------------------------------- scenarios

    @Test
    void aTransferRunsThroughKafkaToCompletionAndPaymentApiSeesEveryStatus() throws Exception {
        String id = Ids.newId().toString();
        try (StubParticipants participants = new StubParticipants(BOOTSTRAP, mapper)) {
            participants.start();
            publishAccepted(id, "ACC-1001", "ACC-1002");

            List<EventEnvelope> status = await(Topics.TRANSFER_STATUS, id, s -> s.size() >= 5);
            assertThat(statuses(status)).containsExactly("FUNDS_HELD", "SCREENED", "CAPTURED", "CREDITED", "COMPLETED");
            assertThat(status).allSatisfy(e -> {
                assertThat(e.type()).isEqualTo("TransferStatusChanged");
                assertThat(e.correlationId()).isEqualTo("corr-" + id);
                assertThat(e.sagaId()).isNotBlank();
            });
            List<EventEnvelope> events = await(Topics.TRANSFER_EVENTS, id,
                    s -> s.stream().anyMatch(e -> e.type().equals("TransferCompleted")));
            assertThat(events.stream().map(EventEnvelope::type)).contains("TransferAccepted", "TransferCompleted");
            awaitSaga(id, "COMPLETED");
        }
    }

    @Test
    void aCreditFailureIsCompensatedOverKafka() throws Exception {
        String id = Ids.newId().toString();
        try (StubParticipants participants = new StubParticipants(BOOTSTRAP, mapper)) {
            participants.start();
            publishAccepted(id, "ACC-1001", "ACC-9999");

            List<EventEnvelope> status = await(Topics.TRANSFER_STATUS, id, s -> s.size() >= 4);
            assertThat(statuses(status)).containsExactly("FUNDS_HELD", "SCREENED", "CAPTURED", "FAILED");
            assertThat(status.get(3).payload().get("reason").asText()).isEqualTo("CREDIT_FAILED:ACCOUNT_NOT_FOUND");
            awaitSaga(id, "FAILED");
            List<EventEnvelope> commands = await(Topics.SAGA_COMMANDS_LEDGER, id, s -> s.size() >= 4);
            assertThat(commands.stream().map(EventEnvelope::type)).containsExactly("HoldFunds", "CaptureHold",
                    "CreditAccount", "ReverseCapture").doesNotHaveDuplicates();
        }
    }

    @Test
    void aFraudHoldPausesTheSagaOverKafka() throws Exception {
        String id = Ids.newId().toString();
        try (StubParticipants participants = new StubParticipants(BOOTSTRAP, mapper)) {
            participants.start();
            publishAccepted(id, "ACC-0666", "ACC-1002");

            List<EventEnvelope> status = await(Topics.TRANSFER_STATUS, id, s -> s.size() >= 2);
            assertThat(statuses(status)).containsExactly("FUNDS_HELD", "FRAUD_HOLD");
            awaitSaga(id, "PAUSED");
            Thread.sleep(5_000);                                    // longer than the 3 s command timeout
            assertThat(sagaStatus(id)).isEqualTo("PAUSED");          // the sweeper does not touch a held saga
            assertThat(await(Topics.SAGA_COMMANDS_LEDGER, id, s -> s.size() >= 1)).hasSize(1);   // only HoldFunds
        }
    }

    @Test
    void whenTheLedgerIsDownCommandsWaitAndTheSweeperReissuesThenEverythingCompletesWhenItReturns()
            throws Exception {
        String id = Ids.newId().toString();
        publishAccepted(id, "ACC-1001", "ACC-1002");               // no participants running: the ledger is down

        // the command is queued, then (3 s later) re-issued by the sweeper with the SAME commandId
        List<EventEnvelope> commands = await(Topics.SAGA_COMMANDS_LEDGER, id, s -> s.size() >= 2);
        assertThat(commands.get(0).type()).isEqualTo("HoldFunds");
        assertThat(commands.get(1).eventId()).isEqualTo(commands.get(0).eventId());
        assertThat(sagaStatus(id)).isEqualTo("RUNNING");
        assertThat(jdbc.queryForObject("SELECT current_step FROM sagas WHERE transfer_id = ?::uuid", String.class, id))
                .isEqualTo("HOLD_FUNDS");

        try (StubParticipants ledgerBackUp = new StubParticipants(BOOTSTRAP, mapper)) {
            ledgerBackUp.start();                                    // reads the queued commands from the start
            List<EventEnvelope> status = await(Topics.TRANSFER_STATUS, id, s -> s.size() >= 5);
            assertThat(statuses(status)).containsExactly("FUNDS_HELD", "SCREENED", "CAPTURED", "CREDITED", "COMPLETED");
            awaitSaga(id, "COMPLETED");
        }
    }

    @Test
    void aStoppedReplyConsumerLosesNothingAndCatchesUpOnRestart() throws Exception {
        var container = registry.getListenerContainer(SagaReplyListener.LISTENER_ID);
        assertThat(container).isNotNull();
        container.stop();                                           // the orchestrator "crashes" mid-saga
        String id = Ids.newId().toString();
        try (StubParticipants participants = new StubParticipants(BOOTSTRAP, mapper)) {
            participants.start();
            publishAccepted(id, "ACC-1001", "ACC-1002");

            await(Topics.SAGA_REPLIES, id, s -> s.size() >= 1);      // the reply is on the topic, unconsumed
            Thread.sleep(2_000);
            assertThat(jdbc.queryForObject("SELECT current_step FROM sagas WHERE transfer_id = ?::uuid", String.class, id))
                    .isEqualTo("HOLD_FUNDS");                        // no progress while the consumer is down

            container.start();                                       // restart: offsets were never committed
            List<EventEnvelope> status = await(Topics.TRANSFER_STATUS, id, s -> s.size() >= 5);
            assertThat(statuses(status)).containsExactly("FUNDS_HELD", "SCREENED", "CAPTURED", "CREDITED", "COMPLETED");
            awaitSaga(id, "COMPLETED");
        } finally {
            if (!container.isRunning()) {
                container.start();
            }
        }
    }
}
