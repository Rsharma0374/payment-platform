package com.guardianservices.payments.ledger.dlq;

import static com.guardianservices.payments.ledger.support.Auth.as;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.guardianservices.payments.common.events.EventEnvelope;
import com.guardianservices.payments.common.events.Topics;
import com.guardianservices.payments.common.ids.Ids;
import com.guardianservices.payments.ledger.support.TestDatabase;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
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
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/** DLQ inspection and replay against a real broker: OPS only, whitelisted, schema re-validated, audited. */
@Testcontainers
@AutoConfigureMockMvc
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
class DlqReplayIT {

    private static final int PORT = freePort();

    // Same single-node KRaft broker as infra/docker-compose.yml, advertised on a pre-chosen host port.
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

    private static String bootstrap() {
        return "localhost:" + PORT;
    }

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestDatabase.register(registry);
        registry.add("spring.kafka.bootstrap-servers", DlqReplayIT::bootstrap);
    }

    private static final String TOPIC = Topics.SAGA_COMMANDS_LEDGER;
    private static final String DLQ = Topics.dlq(TOPIC);

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;

    private Properties props(boolean producer) {
        Properties p = new Properties();
        p.put("bootstrap.servers", bootstrap());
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
    void opsInspectsAndReplaysOnlyValidDeadLettersAndTheReplayIsAudited() throws Exception {
        String transferId = "T-" + Ids.newId();
        String valid = mapper.writeValueAsString(new EventEnvelope(Ids.newId(), "HoldFunds", 1, Instant.now(),
                "corr-dlq", null, "saga-dlq", transferId, "orchestrator",
                mapper.valueToTree(Map.of("accountId", "ACC-99999999", "amountMinor", 1, "currency", "INR",
                        "password", "hunter2")))); // sensitive field must be masked in the peek
        long baseline;
        try (KafkaProducer<String, String> p = new KafkaProducer<>(props(true))) {
            baseline = p.send(new ProducerRecord<>(DLQ, 0, transferId, valid)).get().offset();
            p.send(new ProducerRecord<>(DLQ, 0, "bad-" + transferId, "this is not json")).get();
        }

        mvc.perform(get("/api/v1/ops/dlq/" + TOPIC).with(as("ops1", "OPS"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.dlqTopic").value(DLQ)).andExpect(jsonPath("$.messages").value(2));

        String peek = mvc.perform(get("/api/v1/ops/dlq/" + TOPIC + "/messages?partition=0&fromOffset=" + baseline)
                        .with(as("ops1", "OPS")))
                .andExpect(status().isOk()).andExpect(jsonPath("$", hasSize(2)))
                .andExpect(jsonPath("$[0].valid").value(true)).andExpect(jsonPath("$[1].valid").value(false))
                .andReturn().getResponse().getContentAsString();
        assertThat(peek).doesNotContain("hunter2");

        mvc.perform(post("/api/v1/ops/dlq/" + TOPIC + "/replay").with(as("ops1", "OPS"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"partition\":0,\"fromOffset\":" + baseline + ",\"count\":2}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.read").value(2))
                .andExpect(jsonPath("$.replayed").value(1)).andExpect(jsonPath("$.rejected", hasSize(1)))
                .andExpect(jsonPath("$.rejected[0].offset").value(baseline + 1));

        // the valid message is back on the ORIGINAL topic, stamped with who replayed it
        List<ConsumerRecord<String, String>> back = consume(TOPIC, transferId, 1);
        assertThat(back).hasSize(1);
        assertThat(back.get(0).value()).isEqualTo(valid);
        assertThat(new String(back.get(0).headers().lastHeader("x-replayed-by").value(), StandardCharsets.UTF_8))
                .isEqualTo("ops1");
        // the invalid one was NOT republished
        assertThat(consume(TOPIC, "bad-" + transferId, 1)).isEmpty();
    }

    @Test
    void onlyOpsAndOnlyWhitelistedTopicsAndBoundedRequests() throws Exception {
        for (String role : new String[] {"MAKER", "CHECKER", "ADMIN"}) {
            mvc.perform(get("/api/v1/ops/dlq/" + TOPIC).with(as("u1", role))).andExpect(status().isForbidden());
            mvc.perform(post("/api/v1/ops/dlq/" + TOPIC + "/replay").with(as("u1", role))
                    .contentType(MediaType.APPLICATION_JSON).content("{\"partition\":0,\"fromOffset\":0,\"count\":1}"))
                    .andExpect(status().isForbidden());
        }
        mvc.perform(get("/api/v1/ops/dlq/" + TOPIC)).andExpect(status().isUnauthorized());
        // a topic this service does not consume cannot be read or written, whatever the caller asks
        mvc.perform(get("/api/v1/ops/dlq/payments.transfer.status").with(as("ops1", "OPS")))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/ops/dlq/payments.audit/replay").with(as("ops1", "OPS"))
                .contentType(MediaType.APPLICATION_JSON).content("{\"partition\":0,\"fromOffset\":0,\"count\":1}"))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/ops/dlq/" + TOPIC + "/replay").with(as("ops1", "OPS"))
                .contentType(MediaType.APPLICATION_JSON).content("{\"partition\":0,\"fromOffset\":0,\"count\":100000}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void replayIsRecordedInTheAuditStream() throws Exception {
        String transferId = "T-" + Ids.newId();
        try (KafkaProducer<String, String> p = new KafkaProducer<>(props(true))) {
            p.send(new ProducerRecord<>(DLQ, 0, transferId, "garbage")).get();
        }
        long before = replayAudits();
        mvc.perform(post("/api/v1/ops/dlq/" + TOPIC + "/replay").with(as("ops2", "OPS"))
                .contentType(MediaType.APPLICATION_JSON).content("{\"partition\":0,\"fromOffset\":0,\"count\":100}"))
                .andExpect(status().isOk());
        assertThat(replayAudits()).isEqualTo(before + 1);
    }

    private long replayAudits() {
        return jdbc.queryForObject("SELECT count(*) FROM outbox WHERE topic = ? AND payload::text LIKE '%DlqReplayed%'",
                Long.class, Topics.AUDIT);
    }
}
