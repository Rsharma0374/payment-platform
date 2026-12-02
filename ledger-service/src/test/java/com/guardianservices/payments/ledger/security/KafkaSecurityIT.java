package com.guardianservices.payments.ledger.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.admin.ScramCredentialInfo;
import org.apache.kafka.clients.admin.ScramMechanism;
import org.apache.kafka.clients.admin.UserScramCredentialUpsertion;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.acl.AccessControlEntry;
import org.apache.kafka.common.acl.AclBinding;
import org.apache.kafka.common.acl.AclOperation;
import org.apache.kafka.common.acl.AclPermissionType;
import org.apache.kafka.common.errors.AuthenticationException;
import org.apache.kafka.common.errors.GroupAuthorizationException;
import org.apache.kafka.common.errors.TopicAuthorizationException;
import org.apache.kafka.common.resource.PatternType;
import org.apache.kafka.common.resource.ResourcePattern;
import org.apache.kafka.common.resource.ResourceType;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/**
 * SEC-10 against a real broker with SASL/SCRAM-SHA-512 and the StandardAuthorizer in default-deny: the ACL policy that
 * ships ({@code infra/kafka/acls.csv}) is applied and then every service principal is tried against every topic with a
 * real producer and consumer. The client settings come from the production file {@code payments-kafka-secure.yml},
 * so a typo in it fails here. TLS is not exercised (SASL_PLAINTEXT stands in; the protocol is the only difference).
 */
@Testcontainers
class KafkaSecurityIT {

    private static final int PORT = freePort();
    private static final Path ACLS = Path.of("../infra/kafka/acls.csv");
    private static final Map<String, String> PASSWORDS = Map.of(
            "payment-api", "pw-api", "orchestrator", "pw-orch", "ledger-service", "pw-ledger", "fraud-screening", "pw-fraud");

    private static final List<String> TOPICS = List.of(
            "payments.transfer.events", "payments.saga.commands.ledger", "payments.saga.commands.fraud",
            "payments.saga.replies", "payments.transfer.status", "payments.fraud.holdqueue", "payments.audit",
            "payments.transfer.events.dlq", "payments.saga.commands.ledger.dlq", "payments.saga.commands.fraud.dlq",
            "payments.saga.replies.dlq", "payments.transfer.status.dlq");

    @Container
    static final GenericContainer<?> KAFKA = new GenericContainer<>(DockerImageName.parse("apache/kafka:3.9.0"))
            .withEnv(Map.ofEntries(
                    Map.entry("KAFKA_NODE_ID", "1"),
                    Map.entry("KAFKA_PROCESS_ROLES", "broker,controller"),
                    Map.entry("KAFKA_LISTENERS", "PLAINTEXT://:29092,CONTROLLER://:9093,EXTERNAL://:9092"),
                    Map.entry("KAFKA_ADVERTISED_LISTENERS", "PLAINTEXT://localhost:29092,EXTERNAL://localhost:" + PORT),
                    Map.entry("KAFKA_LISTENER_SECURITY_PROTOCOL_MAP",
                            "CONTROLLER:PLAINTEXT,PLAINTEXT:PLAINTEXT,EXTERNAL:SASL_PLAINTEXT"),
                    Map.entry("KAFKA_CONTROLLER_QUORUM_VOTERS", "1@localhost:9093"),
                    Map.entry("KAFKA_CONTROLLER_LISTENER_NAMES", "CONTROLLER"),
                    Map.entry("KAFKA_INTER_BROKER_LISTENER_NAME", "PLAINTEXT"),
                    Map.entry("KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR", "1"),
                    Map.entry("KAFKA_TRANSACTION_STATE_LOG_REPLICATION_FACTOR", "1"),
                    Map.entry("KAFKA_TRANSACTION_STATE_LOG_MIN_ISR", "1"),
                    Map.entry("KAFKA_GROUP_INITIAL_REBALANCE_DELAY_MS", "0"),
                    Map.entry("KAFKA_SASL_ENABLED_MECHANISMS", "PLAIN,SCRAM-SHA-512"),
                    // a bootstrap admin over PLAIN creates the SCRAM users; services authenticate with SCRAM
                    Map.entry("KAFKA_LISTENER_NAME_EXTERNAL_PLAIN_SASL_JAAS_CONFIG",
                            "org.apache.kafka.common.security.plain.PlainLoginModule required user_admin=\"adminpw\";"),
                    Map.entry("KAFKA_LISTENER_NAME_EXTERNAL_SCRAM___SHA___512_SASL_JAAS_CONFIG",
                            "org.apache.kafka.common.security.scram.ScramLoginModule required;"),
                    Map.entry("KAFKA_AUTHORIZER_CLASS_NAME", "org.apache.kafka.metadata.authorizer.StandardAuthorizer"),
                    Map.entry("KAFKA_ALLOW_EVERYONE_IF_NO_ACL_FOUND", "false"),
                    Map.entry("KAFKA_SUPER_USERS", "User:admin;User:ANONYMOUS"),   // ANONYMOUS = the internal plaintext listener
                    Map.entry("KAFKA_HEAP_OPTS", "-Xms128m -Xmx512m")))
            .withCreateContainerCmdModifier(cmd -> cmd.withHostConfig(new HostConfig().withPortBindings(
                    new PortBinding(Ports.Binding.bindPort(PORT), new ExposedPort(9092)))))
            .waitingFor(Wait.forLogMessage(".*Kafka Server started.*", 1).withStartupTimeout(Duration.ofSeconds(120)));

    /** One CSV row of infra/kafka/acls.csv. */
    private record Grant(String principal, String operation, String type, String name, String pattern) {
    }

    private static final List<Grant> GRANTS = new ArrayList<>();

    @Configuration
    @EnableConfigurationProperties(KafkaProperties.class)
    static class Cfg {
    }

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

    private static Map<String, Object> adminProps() {
        Map<String, Object> p = new HashMap<>();
        p.put("bootstrap.servers", bootstrap());
        p.put("security.protocol", "SASL_PLAINTEXT");
        p.put("sasl.mechanism", "PLAIN");
        p.put("sasl.jaas.config",
                "org.apache.kafka.common.security.plain.PlainLoginModule required username=\"admin\" password=\"adminpw\";");
        return p;
    }

    /** The client properties exactly as a service in the prod profile would build them from payments-kafka-secure.yml. */
    private static Map<String, Object> client(String user, String password, boolean producer) {
        Map<String, Object> out = new HashMap<>();
        new ApplicationContextRunner().withUserConfiguration(Cfg.class)
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withPropertyValues("spring.config.import=classpath:payments-kafka-secure.yml",
                        "KAFKA_BOOTSTRAP_SERVERS=" + bootstrap(), "KAFKA_SECURITY_PROTOCOL=SASL_PLAINTEXT",
                        "KAFKA_USERNAME=" + user, "KAFKA_PASSWORD=" + password)
                .run(ctx -> {
                    KafkaProperties kp = ctx.getBean(KafkaProperties.class);
                    out.putAll(producer ? kp.buildProducerProperties(null) : kp.buildConsumerProperties(null));
                });
        out.put("request.timeout.ms", "8000");
        out.put("default.api.timeout.ms", "10000");
        out.put("max.block.ms", "10000");
        if (producer) {
            out.put("key.serializer", StringSerializer.class);
            out.put("value.serializer", StringSerializer.class);
        } else {
            out.put("key.deserializer", StringDeserializer.class);
            out.put("value.deserializer", StringDeserializer.class);
            out.put("group.id", "probe-" + UUID.randomUUID());
            out.put("enable.auto.commit", "false");
        }
        return out;
    }

    @BeforeAll
    static void provisionLikeSecureSetupDoes() throws Exception {
        for (String line : Files.readAllLines(ACLS)) {
            String t = line.trim();
            if (t.isEmpty() || t.startsWith("#")) {
                continue;
            }
            String[] c = t.split(",");
            GRANTS.add(new Grant(c[0], c[1], c[2], c[3], c[4]));
        }
        try (Admin admin = Admin.create(adminProps())) {
            List<NewTopic> topics = TOPICS.stream().map(n -> new NewTopic(n, 1, (short) 1)).toList();
            admin.createTopics(topics).all().get(30, TimeUnit.SECONDS);
            for (var e : PASSWORDS.entrySet()) {
                admin.alterUserScramCredentials(List.of(new UserScramCredentialUpsertion(e.getKey(),
                        new ScramCredentialInfo(ScramMechanism.SCRAM_SHA_512, 4096),
                        e.getValue().getBytes(StandardCharsets.UTF_8)))).all().get(30, TimeUnit.SECONDS);
            }
            List<AclBinding> bindings = GRANTS.stream().map(g -> new AclBinding(
                    new ResourcePattern(ResourceType.valueOf(g.type()), g.name(), PatternType.valueOf(g.pattern())),
                    new AccessControlEntry("User:" + g.principal(), "*", AclOperation.valueOf(g.operation()),
                            AclPermissionType.ALLOW))).toList();
            admin.createAcls(bindings).all().get(30, TimeUnit.SECONDS);
        }
    }

    private boolean granted(String principal, String operation, String type, String name) {
        return GRANTS.stream().anyMatch(g -> g.principal().equals(principal) && g.operation().equals(operation)
                && g.type().equals(type) && (g.pattern().equals("LITERAL") ? g.name().equals(name) : name.startsWith(g.name())));
    }

    private static boolean denied(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c instanceof TopicAuthorizationException || c instanceof GroupAuthorizationException) {
                return true;
            }
        }
        return false;
    }

    private static String write(KafkaProducer<String, String> producer, String topic) {
        try {
            producer.send(new ProducerRecord<>(topic, "k", "{}")).get(15, TimeUnit.SECONDS);
            return "ALLOWED";
        } catch (ExecutionException e) {
            return denied(e) ? "DENIED" : "ERROR " + e;
        } catch (Exception e) {
            return "ERROR " + e;
        }
    }

    private static String read(String user, String topic) {
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(client(user, PASSWORDS.get(user), false))) {
            TopicPartition tp = new TopicPartition(topic, 0);
            consumer.assign(List.of(tp));
            consumer.seekToBeginning(List.of(tp));        // no committed-offset lookup, which would need GROUP READ
            consumer.poll(Duration.ofMillis(800));
            return "ALLOWED";
        } catch (Exception e) {
            return denied(e) ? "DENIED" : "ERROR " + e;
        }
    }

    @Test
    void everyServicePrincipalCanReadAndWriteExactlyWhatThePolicyGrantsAndNothingElse() {
        Map<String, String> mismatches = new java.util.TreeMap<>();
        for (String user : PASSWORDS.keySet()) {
            try (KafkaProducer<String, String> producer = new KafkaProducer<>(client(user, PASSWORDS.get(user), true))) {
                for (String topic : TOPICS) {
                    String w = write(producer, topic);
                    String expectedW = granted(user, "WRITE", "TOPIC", topic) ? "ALLOWED" : "DENIED";
                    if (!w.equals(expectedW)) {
                        mismatches.put(user + " WRITE " + topic, "expected " + expectedW + " but got " + w);
                    }
                }
            }
            for (String topic : TOPICS) {
                String r = read(user, topic);
                String expectedR = granted(user, "READ", "TOPIC", topic) ? "ALLOWED" : "DENIED";
                if (!r.equals(expectedR)) {
                    mismatches.put(user + " READ " + topic, "expected " + expectedR + " but got " + r);
                }
            }
        }
        assertThat(mismatches).as("principal/topic operations that disagree with infra/kafka/acls.csv").isEmpty();
    }

    @Test
    void theSpecificForgeriesTheAclsExistToStopAreRefused() {
        // a compromised payment-api cannot command the ledger or fake a status; a compromised ledger cannot command itself
        // via the orchestrator's topics, impersonate the orchestrator, or read other services' traffic
        try (KafkaProducer<String, String> api = new KafkaProducer<>(client("payment-api", "pw-api", true));
             KafkaProducer<String, String> ledger = new KafkaProducer<>(client("ledger-service", "pw-ledger", true));
             KafkaProducer<String, String> fraud = new KafkaProducer<>(client("fraud-screening", "pw-fraud", true))) {
            assertThat(write(api, "payments.saga.commands.ledger")).isEqualTo("DENIED");
            assertThat(write(api, "payments.saga.replies")).isEqualTo("DENIED");
            assertThat(write(ledger, "payments.transfer.status")).isEqualTo("DENIED");
            assertThat(write(ledger, "payments.saga.commands.fraud")).isEqualTo("DENIED");
            assertThat(write(fraud, "payments.saga.commands.ledger")).isEqualTo("DENIED");
            assertThat(write(ledger, "payments.saga.replies")).isEqualTo("ALLOWED");
        }
        assertThat(read("payment-api", "payments.saga.commands.ledger")).isEqualTo("DENIED");
        assertThat(read("fraud-screening", "payments.saga.commands.ledger")).isEqualTo("DENIED");
    }

    @Test
    void aConsumerGroupIsAuthorisedTooSoAServiceCannotJoinAnotherServicesGroup() {
        Map<String, Object> own = client("ledger-service", "pw-ledger", false);
        own.put("group.id", "ledger-service");
        try (KafkaConsumer<String, String> c = new KafkaConsumer<>(own)) {
            c.subscribe(List.of("payments.saga.commands.ledger"));
            c.poll(Duration.ofSeconds(2));                           // joins its own group: no exception
        }
        Map<String, Object> other = client("ledger-service", "pw-ledger", false);
        other.put("group.id", "orchestrator");
        try (KafkaConsumer<String, String> c = new KafkaConsumer<>(other)) {
            c.subscribe(List.of("payments.saga.commands.ledger"));
            assertThatThrownBy(() -> c.poll(Duration.ofSeconds(5))).isInstanceOf(GroupAuthorizationException.class);
        }
    }

    @Test
    void theStreamsApplicationOwnsItsPrefixedInternalTopicsAndOthersCannotTouchThem() throws Exception {
        String internal = "fraud-screening-velocity-velocity-1m-repartition";
        Map<String, Object> fraud = client("fraud-screening", "pw-fraud", true);
        try (Admin admin = Admin.create(fraud)) {
            admin.createTopics(List.of(new NewTopic(internal, 1, (short) 1))).all().get(20, TimeUnit.SECONDS);
        }
        try (Admin admin = Admin.create(client("ledger-service", "pw-ledger", true))) {
            assertThatThrownBy(() -> admin.createTopics(List.of(new NewTopic("fraud-screening-velocity-x", 1, (short) 1)))
                    .all().get(20, TimeUnit.SECONDS)).satisfies(t -> assertThat(denied(t)).isTrue());
        }
    }

    @Test
    void aWrongPasswordAndAnUnknownUserCannotAuthenticateAtAll() {
        for (Map.Entry<String, String> bad : Map.of("ledger-service", "not-the-password", "mallory", "whatever").entrySet()) {
            try (Admin admin = Admin.create(client(bad.getKey(), bad.getValue(), true))) {
                assertThatThrownBy(() -> admin.describeCluster().nodes().get(15, TimeUnit.SECONDS))
                        .as(bad.getKey()).satisfies(t -> {
                            boolean auth = false;
                            for (Throwable c = t; c != null; c = c.getCause()) {
                                auth |= c instanceof AuthenticationException;
                            }
                            assertThat(auth).isTrue();
                        });
            }
        }
    }

    @Test
    void theProductionClientConfigurationFailsFastWithoutCredentialsAndDefaultsToTls() {
        ApplicationContextRunner runner = new ApplicationContextRunner().withUserConfiguration(Cfg.class)
                .withConfiguration(org.springframework.boot.autoconfigure.AutoConfigurations.of(
                        com.guardianservices.payments.common.kafka.KafkaSecurityAutoConfiguration.class))
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withPropertyValues("spring.config.import=classpath:payments-kafka-secure.yml");
        // missing KAFKA_PASSWORD (and the others): the context cannot even start; nothing falls back to an open connection
        runner.withPropertyValues("KAFKA_BOOTSTRAP_SERVERS=b:9093", "KAFKA_USERNAME=svc").run(ctx -> {
            assertThat(ctx).hasFailed();
            assertThat(ctx.getStartupFailure()).hasStackTraceContaining("KAFKA_USERNAME / KAFKA_PASSWORD");
        });
        runner.withPropertyValues("KAFKA_USERNAME=svc", "KAFKA_PASSWORD=p").run(ctx -> {
            assertThat(ctx).hasFailed();
            assertThat(ctx.getStartupFailure()).hasStackTraceContaining("KAFKA_BOOTSTRAP_SERVERS");
        });
        runner.withPropertyValues("KAFKA_BOOTSTRAP_SERVERS=b:9093", "KAFKA_USERNAME=svc", "KAFKA_PASSWORD=p",
                "KAFKA_SECURITY_PROTOCOL=PLAINTEXT").run(ctx -> assertThat(ctx).hasFailed());
        // with credentials but no explicit protocol: SASL over TLS
        runner.withPropertyValues("KAFKA_BOOTSTRAP_SERVERS=b:9093", "KAFKA_USERNAME=svc", "KAFKA_PASSWORD=p").run(ctx -> {
            Map<String, Object> props = ctx.getBean(KafkaProperties.class).buildProducerProperties(null);
            assertThat(props.get("security.protocol")).isEqualTo("SASL_SSL");
            assertThat(props.get("sasl.mechanism")).isEqualTo("SCRAM-SHA-512");
            assertThat(String.valueOf(props.get("sasl.jaas.config"))).contains("ScramLoginModule required")
                    .contains("username=\"svc\"").contains("password=\"p\"");
        });
    }

    @Test
    void theAclFileCoversExactlyTheTopicsTheServicesUse() {
        Set<String> inPolicy = new TreeSet<>();
        GRANTS.stream().filter(g -> g.type().equals("TOPIC") && g.pattern().equals("LITERAL")).forEach(g -> inPolicy.add(g.name()));
        // every platform topic is used by someone; nothing outside the platform's topics is granted
        assertThat(inPolicy).isSubsetOf(TOPICS);
        assertThat(inPolicy).containsAll(List.of("payments.transfer.events", "payments.saga.commands.ledger",
                "payments.saga.commands.fraud", "payments.saga.replies", "payments.transfer.status", "payments.audit"));
        assertThat(GRANTS.stream().map(Grant::principal).collect(java.util.stream.Collectors.toSet()))
                .containsExactlyInAnyOrderElementsOf(PASSWORDS.keySet());
    }
}
