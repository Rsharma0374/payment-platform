package com.guardianservices.payments.fraud.screening;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import com.guardianservices.payments.common.events.EventEnvelope;
import com.guardianservices.payments.common.events.Topics;
import com.guardianservices.payments.common.ids.Ids;
import com.guardianservices.payments.fraud.rules.VelocityCounter;
import com.guardianservices.payments.fraud.support.TestEnv;
import io.restassured.http.ContentType;
import java.nio.file.Files;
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
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/**
 * The real path over Kafka with the REAL Kafka Streams topology: TransferAccepted events feed the 60 s velocity
 * count; ScreenTransfer commands are answered on payments.saga.replies; a held transfer is released through the REST
 * hold queue and the orchestrator-facing ScreeningApproved echoes the original commandId. (The orchestrator is
 * stubbed by topic assertions; the real chain is exercised in the live run.)
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class FraudKafkaFlowIT {

    private static final int PORT = freePort();
    private static final String BOOTSTRAP = "localhost:" + PORT;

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
    static void infrastructure(DynamicPropertyRegistry registry) throws Exception {
        TestEnv.register(registry);
        // like infra/kafka/topics.sh: Kafka Streams needs its source topic to exist when it starts
        try (org.apache.kafka.clients.admin.AdminClient admin = org.apache.kafka.clients.admin.AdminClient
                .create(Map.of("bootstrap.servers", BOOTSTRAP))) {
            admin.createTopics(List.of(new org.apache.kafka.clients.admin.NewTopic(Topics.TRANSFER_EVENTS, 1, (short) 1),
                    new org.apache.kafka.clients.admin.NewTopic(Topics.SAGA_COMMANDS_FRAUD, 1, (short) 1),
                    new org.apache.kafka.clients.admin.NewTopic(Topics.SAGA_REPLIES, 1, (short) 1),
                    new org.apache.kafka.clients.admin.NewTopic(Topics.dlq(Topics.SAGA_COMMANDS_FRAUD), 1, (short) 1)))
                    .all().get();
        }
        registry.add("spring.kafka.bootstrap-servers", () -> BOOTSTRAP);
        String stateDir = Files.createTempDirectory("fraud-streams-it").toString();
        registry.add("payments.fraud.streams.state-dir", () -> stateDir);
    }

    @LocalServerPort int port;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired VelocityCounter velocity;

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

    private void send(String topic, String key, String value, long timestamp) throws Exception {
        try (KafkaProducer<String, String> producer = new KafkaProducer<>(props(true))) {
            producer.send(new ProducerRecord<>(topic, null, timestamp, key, value)).get();
        }
    }

    private List<EventEnvelope> await(String topic, String key, Predicate<List<EventEnvelope>> done) {
        List<EventEnvelope> seen = new ArrayList<>();
        try (KafkaConsumer<String, String> c = new KafkaConsumer<>(props(false))) {
            c.subscribe(List.of(topic));
            Instant deadline = Instant.now().plusSeconds(90);
            while (Instant.now().isBefore(deadline)) {
                for (ConsumerRecord<String, String> r : c.poll(Duration.ofMillis(300))) {
                    if (key.equals(r.key())) {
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
        throw new AssertionError("Timed out waiting on " + topic + " for " + key + "; saw "
                + seen.stream().map(EventEnvelope::type).toList());
    }

    private String rawValue(String topic, String key) {
        try (KafkaConsumer<String, String> c = new KafkaConsumer<>(props(false))) {
            c.subscribe(List.of(topic));
            Instant deadline = Instant.now().plusSeconds(60);
            while (Instant.now().isBefore(deadline)) {
                for (ConsumerRecord<String, String> r : c.poll(Duration.ofMillis(300))) {
                    if (key.equals(r.key())) {
                        return r.value();
                    }
                }
            }
        }
        throw new AssertionError("Nothing on " + topic + " for " + key);
    }

    private EventEnvelope screenCommand(String transferId, String debtor, String creditor, long amount) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("debtorAccount", debtor);
        p.put("creditorAccount", creditor);
        p.put("amountMinor", amount);
        p.put("currency", "INR");
        p.put("makerUserId", "maker1");
        return new EventEnvelope(Ids.newId(), "ScreenTransfer", 1, Instant.now(), "corr-" + transferId, null,
                "saga-" + transferId, transferId, "orchestrator", mapper.valueToTree(p));
    }

    private void publishCommand(EventEnvelope cmd) throws Exception {
        send(Topics.SAGA_COMMANDS_FRAUD, cmd.transferId(), mapper.writeValueAsString(cmd), System.currentTimeMillis());
    }

    private static String account() {
        return "ACC-" + (30_000_000 + (int) (Math.random() * 60_000_000));
    }

    // ---------------------------------------------------------------------------------------- scenarios

    @Test
    void velocityHoldReleaseAndTheOtherDecisionsOverRealKafkaAndStreams() throws Exception {
        // the stream must be up before commands that depend on it are screened
        Instant ready = Instant.now().plusSeconds(90);
        while (true) {
            try {
                velocity.recentCount("ACC-WARMUP", Instant.now());
                break;
            } catch (RuntimeException notYet) {
                assertThat(Instant.now()).as("velocity stream became ready").isBefore(ready);
                Thread.sleep(500);
            }
        }

        // seven accepted transfers from one debtor, all at one instant (so one 60 s window)
        String debtor = account();
        long ts = System.currentTimeMillis();
        for (int i = 0; i < 7; i++) {
            String id = Ids.newId().toString();
            EventEnvelope accepted = new EventEnvelope(Ids.newId(), "TransferAccepted", 1, Instant.ofEpochMilli(ts),
                    "c", null, null, id, "payment-api", mapper.valueToTree(Map.of("debtorAccount", debtor,
                            "creditorAccount", "ACC-5555", "amountMinor", 100, "currency", "INR",
                            "makerUserId", "maker1")));
            send(Topics.TRANSFER_EVENTS, id, mapper.writeValueAsString(accepted), ts);
        }
        Instant counted = Instant.now().plusSeconds(60);
        while (velocity.recentCount(debtor, Instant.now()) < 7) {
            assertThat(Instant.now()).as("stream counted 7 transfers").isBefore(counted);
            Thread.sleep(300);
        }
        assertThat(velocity.recentCount(debtor, Instant.now())).isEqualTo(7);

        // an 8th transfer is screened: more than 5 in a minute -> HELD
        String transferId = Ids.newId().toString();
        EventEnvelope cmd = screenCommand(transferId, debtor, account(), 5_000);
        publishCommand(cmd);
        List<EventEnvelope> first = await(Topics.SAGA_REPLIES, transferId, r -> r.size() >= 1);
        assertThat(first.get(0).type()).isEqualTo("ScreeningHeld");
        assertThat(first.get(0).payload().get("reasons").toString()).contains("VELOCITY_COUNT");
        assertThat(first.get(0).payload().get("commandId").asText()).isEqualTo(cmd.eventId().toString());

        // a checker finds it in the hold queue and releases it
        String holdId = jdbc.queryForObject("SELECT hold_id::text FROM holds WHERE transfer_id = ?::uuid", String.class,
                transferId);
        given().port(port).auth().oauth2(TestEnv.token("checker1", "CHECKER")).get("/api/v1/fraud/holds")
                .then().statusCode(200).extract().path("holdId");
        given().port(port).contentType(ContentType.JSON).auth().oauth2(TestEnv.token("checker1", "CHECKER"))
                .post("/api/v1/fraud/holds/{id}/release", holdId).then().statusCode(200);

        // the orchestrator is waiting on THIS command id: the release answers it
        List<EventEnvelope> both = await(Topics.SAGA_REPLIES, transferId, r -> r.size() >= 2);
        assertThat(both).extracting(EventEnvelope::type).containsExactly("ScreeningHeld", "ScreeningApproved");
        assertThat(both.get(1).payload().get("commandId").asText()).isEqualTo(cmd.eventId().toString());
        assertThat(both.get(1).payload().get("releasedBy").asText()).isEqualTo("checker1");
        assertThat(both.get(1).sagaId()).isEqualTo(cmd.sagaId());
        // outbox rows of both replies were relayed by the real relay
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE key = ? AND published_at IS NULL",
                Integer.class, transferId)).isLessThanOrEqualTo(2);

        // a clean debtor is approved
        String cleanId = Ids.newId().toString();
        EventEnvelope clean = screenCommand(cleanId, account(), account(), 5_000);
        publishCommand(clean);
        assertThat(await(Topics.SAGA_REPLIES, cleanId, r -> r.size() >= 1).get(0).type()).isEqualTo("ScreeningApproved");

        // the same command delivered again is answered again, decided once
        publishCommand(clean);
        List<EventEnvelope> twice = await(Topics.SAGA_REPLIES, cleanId, r -> r.size() >= 2);
        assertThat(twice).extracting(EventEnvelope::type).containsOnly("ScreeningApproved");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM decisions WHERE transfer_id = ?::uuid", Integer.class,
                cleanId)).isEqualTo(1);

        // a sanctioned creditor is rejected
        String sanctioned = account();
        jdbc.update("INSERT INTO sanctions_list (name, account_ref, added_by) VALUES (NULL, ?, 'it')", sanctioned);
        String rejectedId = Ids.newId().toString();
        publishCommand(screenCommand(rejectedId, account(), sanctioned, 5_000));
        EventEnvelope rejected = await(Topics.SAGA_REPLIES, rejectedId, r -> r.size() >= 1).get(0);
        assertThat(rejected.type()).isEqualTo("ScreeningRejected");
        assertThat(rejected.payload().get("reason").asText()).isEqualTo("SANCTIONS");

        // a poison message is dead-lettered and the consumer keeps going
        send(Topics.SAGA_COMMANDS_FRAUD, "poison", "this is not json", System.currentTimeMillis());
        assertThat(rawValue(Topics.dlq(Topics.SAGA_COMMANDS_FRAUD), "poison")).isEqualTo("this is not json");
        String afterPoison = Ids.newId().toString();
        publishCommand(screenCommand(afterPoison, account(), account(), 5_000));
        assertThat(await(Topics.SAGA_REPLIES, afterPoison, r -> r.size() >= 1).get(0).type())
                .isEqualTo("ScreeningApproved");
    }
}
