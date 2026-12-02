package com.guardianservices.payments.ledger.commands;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.guardianservices.payments.common.events.EventEnvelope;
import com.guardianservices.payments.common.events.Topics;
import com.guardianservices.payments.common.ids.Ids;
import com.guardianservices.payments.ledger.account.AccountType;
import com.guardianservices.payments.ledger.account.repository.AccountRepository;
import com.guardianservices.payments.ledger.journal.JournalKind;
import com.guardianservices.payments.ledger.journal.JournalService;
import com.guardianservices.payments.ledger.journal.PostingLine;
import com.guardianservices.payments.ledger.support.TestDatabase;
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
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/** The real path: Kafka command -> listener -> DB tx -> outbox -> relay -> Kafka reply; poison -> DLQ. */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class LedgerKafkaFlowIT {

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
        registry.add("spring.kafka.bootstrap-servers", LedgerKafkaFlowIT::bootstrap);
    }

    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired AccountRepository accounts;
    @Autowired JournalService journal;
    @Autowired TransactionTemplate tx;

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
                    if (key == null || key.equals(r.key())) {
                        found.add(r);
                    }
                }
            }
        }
        return found;
    }

    @Test
    void commandsFlowThroughKafkaIdempotentlyAndPoisonGoesToTheDlq() throws Exception {
        String debtor = "ACC-" + (50_000_000 + (int) (Math.random() * 1_000_000));
        accounts.insert(debtor, "kafka-test", "INR", AccountType.CUSTOMER);
        accounts.insert("ACC-800000", "system:funding", "INR", AccountType.SUSPENSE);
        tx.executeWithoutResult(s -> journal.post(Ids.newId(), null, JournalKind.ADJUSTMENT, null, "fund", "t",
                List.of(PostingLine.debit("ACC-800000", 1_000, "INR"), PostingLine.credit(debtor, 1_000, "INR")),
                Map.of()));

        String transferId = "T-" + Ids.newId();
        EventEnvelope hold = new EventEnvelope(Ids.newId(), "HoldFunds", 1, Instant.now(), "corr-1", null, "saga-1",
                transferId, "orchestrator", mapper.valueToTree(Map.of("accountId", debtor, "amountMinor", 400,
                        "currency", "INR")));
        String json = mapper.writeValueAsString(hold);

        try (KafkaProducer<String, String> producer = new KafkaProducer<>(props(true))) {
            producer.send(new ProducerRecord<>(Topics.SAGA_COMMANDS_LEDGER, transferId, json)).get();
            // the same command delivered again (at-least-once)
            producer.send(new ProducerRecord<>(Topics.SAGA_COMMANDS_LEDGER, transferId, json)).get();
            // a poison message
            producer.send(new ProducerRecord<>(Topics.SAGA_COMMANDS_LEDGER, "poison", "this is not json")).get();
        }

        List<ConsumerRecord<String, String>> replies = consume(Topics.SAGA_REPLIES, transferId, 2);
        assertThat(replies).hasSize(2);
        for (ConsumerRecord<String, String> r : replies) {
            EventEnvelope reply = mapper.readValue(r.value(), EventEnvelope.class);
            assertThat(reply.type()).isEqualTo("FundsHeld");
            assertThat(reply.causationId()).isEqualTo(hold.eventId().toString());
            assertThat(reply.correlationId()).isEqualTo("corr-1");
            assertThat(reply.sagaId()).isEqualTo("saga-1");
        }
        // held exactly once despite two deliveries
        assertThat(jdbc.queryForObject("SELECT held_balance FROM accounts WHERE account_id = ?", Long.class, debtor))
                .isEqualTo(400);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM holds WHERE transfer_id = ?", Integer.class, transferId))
                .isEqualTo(1);
        // outbox rows were marked published by the relay
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE key = ? AND published_at IS NOT NULL",
                Integer.class, transferId)).isEqualTo(2);

        List<ConsumerRecord<String, String>> dead = consume(Topics.dlq(Topics.SAGA_COMMANDS_LEDGER), "poison", 1);
        assertThat(dead).hasSize(1);
        assertThat(dead.get(0).value()).isEqualTo("this is not json");
        assertThat(dead.get(0).headers().lastHeader("kafka_dlt-exception-fqcn")).isNotNull();
    }
}
