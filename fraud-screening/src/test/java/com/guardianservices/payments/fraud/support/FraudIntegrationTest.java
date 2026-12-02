package com.guardianservices.payments.fraud.support;

import static io.restassured.RestAssured.given;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.guardianservices.payments.common.events.EventEnvelope;
import com.guardianservices.payments.common.events.Topics;
import com.guardianservices.payments.common.ids.Ids;
import com.guardianservices.payments.fraud.rules.VelocityCounter;
import com.guardianservices.payments.fraud.screening.FraudScreeningService;
import io.restassured.http.ContentType;
import io.restassured.specification.RequestSpecification;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Boots fraud-screening on a random port against real Postgres + Redis. Kafka and Streams are off: commands are fed
 * straight to the service, replies are read from the outbox, and the 60 s velocity count is a settable fake.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.kafka.bootstrap-servers=localhost:1",
        "spring.kafka.producer.properties.max.block.ms=500",
        "spring.kafka.listener.auto-startup=false",
        "payments.fraud.streams.enabled=false",
        "payments.outbox.poll-interval=1h"})
@Import(FraudIntegrationTest.FakeVelocity.class)
public abstract class FraudIntegrationTest {

    /** Settable stand-in for the Kafka Streams window store. */
    public static class FakeVelocityCounter implements VelocityCounter {
        public final Map<String, Integer> counts = new ConcurrentHashMap<>();
        public volatile RuntimeException failure;

        @Override
        public int recentCount(String debtorAccount, Instant now) {
            if (failure != null) {
                throw failure;
            }
            return counts.getOrDefault(debtorAccount, 0);
        }
    }

    @TestConfiguration
    static class FakeVelocity {
        @Bean
        @org.springframework.context.annotation.Primary
        FakeVelocityCounter velocityCounter() {
            return new FakeVelocityCounter();
        }
    }

    @LocalServerPort protected int port;
    @Autowired protected JdbcTemplate jdbc;
    @Autowired protected ObjectMapper mapper;
    @Autowired protected FraudScreeningService screening;
    @Autowired protected FakeVelocityCounter velocity;

    @DynamicPropertySource
    static void environment(DynamicPropertyRegistry registry) {
        TestEnv.register(registry);
    }

    // ------------------------------------------------------------------ data

    protected static String user(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    /** An account id no other test uses (rules and Redis state are per debtor, so tests stay independent). */
    protected static String account() {
        return "ACC-" + ThreadLocalRandom.current().nextLong(10_000_000L, 99_999_999L);
    }

    protected EventEnvelope screenCommand(String transferId, String debtor, String creditor, long amount, String maker,
                                          String creditorName) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("debtorAccount", debtor);
        p.put("creditorAccount", creditor);
        p.put("amountMinor", amount);
        p.put("currency", "INR");
        p.put("makerUserId", maker);
        if (creditorName != null) {
            p.put("creditorName", creditorName);
        }
        return new EventEnvelope(Ids.newId(), "ScreenTransfer", 1, Instant.now(), "corr-" + transferId, null,
                "saga-" + transferId, transferId, "orchestrator", mapper.valueToTree(p));
    }

    protected EventEnvelope screenCommand(String transferId, String debtor, String creditor, long amount) {
        return screenCommand(transferId, debtor, creditor, amount, "maker1", null);
    }

    /** Screens a fresh transfer and returns the command and the reply it produced. */
    protected record Screened(EventEnvelope command, EventEnvelope reply, String transferId) {
    }

    protected Screened screen(String debtor, String creditor, long amount) {
        return screen(debtor, creditor, amount, "maker1", null);
    }

    protected Screened screen(String debtor, String creditor, long amount, String maker, String creditorName) {
        String transferId = Ids.newId().toString();
        EventEnvelope cmd = screenCommand(transferId, debtor, creditor, amount, maker, creditorName);
        screening.handle(cmd);
        List<EventEnvelope> out = replies(transferId);
        return new Screened(cmd, out.get(out.size() - 1), transferId);
    }

    protected List<EventEnvelope> replies(String transferId) {
        return jdbc.queryForList("SELECT payload::text FROM outbox WHERE key = ? AND topic = ? ORDER BY id",
                String.class, transferId, Topics.SAGA_REPLIES).stream().map(this::envelope).toList();
    }

    protected List<EventEnvelope> outbox(String key, String topic) {
        return jdbc.queryForList("SELECT payload::text FROM outbox WHERE key = ? AND topic = ? ORDER BY id",
                String.class, key, topic).stream().map(this::envelope).toList();
    }

    protected EventEnvelope envelope(String json) {
        try {
            return mapper.readValue(json, EventEnvelope.class);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    protected JsonNode json(String text) {
        try {
            return mapper.readTree(text);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    protected int count(String sql, Object... args) {
        Integer n = jdbc.queryForObject(sql, Integer.class, args);
        return n == null ? 0 : n;
    }

    protected String holdIdFor(String transferId) {
        return jdbc.queryForObject("SELECT hold_id::text FROM holds WHERE transfer_id = ?::uuid", String.class,
                transferId);
    }

    // ------------------------------------------------------------------ REST

    protected RequestSpecification api() {
        return given().port(port).contentType(ContentType.JSON);
    }

    protected RequestSpecification as(String subject, String... roles) {
        return api().auth().oauth2(TestEnv.token(subject, roles));
    }
}
