package com.guardianservices.payments.api.status;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import com.guardianservices.payments.api.support.TestEnv;
import com.guardianservices.payments.common.events.EventEnvelope;
import com.guardianservices.payments.common.events.Topics;
import com.guardianservices.payments.common.ids.Ids;
import io.restassured.http.ContentType;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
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

/** Real path: HTTP -> DB tx -> outbox -> relay -> Kafka, and Kafka status event -> listener -> DB; poison -> DLQ. */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PaymentApiKafkaFlowIT {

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
        TestEnv.register(registry);
        registry.add("spring.kafka.bootstrap-servers", () -> "localhost:" + PORT);
    }

    @LocalServerPort int port;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;

    private Properties props(boolean producer) {
        Properties p = new Properties();
        p.put("bootstrap.servers", "localhost:" + PORT);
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

    private List<ConsumerRecord<String, String>> consume(String topic, String key, int expected) {
        List<ConsumerRecord<String, String>> found = new ArrayList<>();
        try (KafkaConsumer<String, String> c = new KafkaConsumer<>(props(false))) {
            c.subscribe(List.of(topic));
            Instant deadline = Instant.now().plusSeconds(60);
            while (found.size() < expected && Instant.now().isBefore(deadline)) {
                for (ConsumerRecord<String, String> r : c.poll(Duration.ofMillis(500))) {
                    if (key.equals(r.key())) {
                        found.add(r);
                    }
                }
            }
        }
        return found;
    }

    @Test
    void acceptedTransfersReachKafkaAndStatusEventsComeBackIdempotently() throws Exception {
        String maker = "maker-" + UUID.randomUUID().toString().substring(0, 8);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("endToEndId", "E2E-KAFKA-" + UUID.randomUUID().toString().substring(0, 6));
        body.put("debtorAccount", "ACC-1001");
        body.put("creditorAccount", "ACC-1002");
        body.put("instructedAmount", Map.of("minorUnits", 5_000, "currency", "INR"));
        String id = given().port(port).contentType(ContentType.JSON).auth().oauth2(TestEnv.token(maker, "MAKER"))
                .header("Idempotency-Key", UUID.randomUUID().toString()).body(body).post("/api/v1/transfers")
                .then().statusCode(202).extract().path("transferId");

        // outbox relay -> Kafka (keyed by transferId)
        List<ConsumerRecord<String, String>> accepted = consume(Topics.TRANSFER_EVENTS, id, 1);
        assertThat(accepted).hasSize(1);
        EventEnvelope event = mapper.readValue(accepted.get(0).value(), EventEnvelope.class);
        assertThat(event.type()).isEqualTo("TransferAccepted");
        assertThat(event.payload().get("amountMinor").asLong()).isEqualTo(5_000);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE key = ? AND published_at IS NULL",
                Integer.class, id)).isZero();

        // orchestrator -> payment-api: the same status event delivered twice, then a poison message
        EventEnvelope status = new EventEnvelope(Ids.newId(), "TransferStatusChanged", 1, Instant.now(), "c", null,
                "s", id, "orchestrator", mapper.valueToTree(Map.of("status", "FUNDS_HELD")));
        String json = mapper.writeValueAsString(status);
        try (KafkaProducer<String, String> producer = new KafkaProducer<>(props(true))) {
            producer.send(new ProducerRecord<>(Topics.TRANSFER_STATUS, id, json)).get();
            producer.send(new ProducerRecord<>(Topics.TRANSFER_STATUS, id, json)).get();
            producer.send(new ProducerRecord<>(Topics.TRANSFER_STATUS, "poison", "this is not json")).get();
        }

        Instant deadline = Instant.now().plusSeconds(60);
        String current = "";
        while (Instant.now().isBefore(deadline) && !"FUNDS_HELD".equals(current)) {
            Thread.sleep(300);
            current = jdbc.queryForObject("SELECT status FROM transfers WHERE transfer_id = ?::uuid", String.class, id);
        }
        assertThat(current).isEqualTo("FUNDS_HELD");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE resource_id = ? "
                + "AND action = 'TRANSFER_STATUS_CHANGED'", Integer.class, id)).isEqualTo(1);

        List<ConsumerRecord<String, String>> dead = consume(Topics.dlq(Topics.TRANSFER_STATUS), "poison", 1);
        assertThat(dead).hasSize(1);
        assertThat(dead.get(0).value()).isEqualTo("this is not json");
    }
}
