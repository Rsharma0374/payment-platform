package com.guardianservices.payments.api.support;

import static io.restassured.RestAssured.given;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.guardianservices.payments.common.events.Topics;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

/** Boots payment-api on a random port against real Postgres + Redis. Kafka is not used (outbox is inspected). */
@org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.kafka.bootstrap-servers=localhost:1",
        "spring.kafka.producer.properties.max.block.ms=500",
        "spring.kafka.listener.auto-startup=false",
        "payments.outbox.poll-interval=1h",
        "payments.approval.expiry-poll-interval=1h"})
public abstract class PaymentApiTest {

    protected static final long THRESHOLD = 10_000_000L;

    @LocalServerPort protected int port;
    @Autowired protected JdbcTemplate jdbc;
    @Autowired protected ObjectMapper mapper;
    @Autowired protected StringRedisTemplate redis;
    @Autowired protected TransactionTemplate tx;

    @DynamicPropertySource
    static void environment(DynamicPropertyRegistry registry) {
        TestEnv.register(registry);
    }

    protected static String user(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    protected RequestSpecification api() {
        return given().port(port).contentType(ContentType.JSON);
    }

    protected RequestSpecification as(String subject, String... roles) {
        return api().auth().oauth2(TestEnv.token(subject, roles));
    }

    protected Map<String, Object> body(String endToEndId, long amountMinor) {
        Map<String, Object> amount = new LinkedHashMap<>();
        amount.put("minorUnits", amountMinor);
        amount.put("currency", "INR");
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("endToEndId", endToEndId);
        b.put("debtorAccount", "ACC-1001");
        b.put("creditorAccount", "ACC-1002");
        b.put("instructedAmount", amount);
        b.put("remittanceInfo", "Invoice 4471");
        return b;
    }

    protected Map<String, Object> body(long amountMinor) {
        return body("E2E-" + UUID.randomUUID().toString().substring(0, 12), amountMinor);
    }

    protected Response submit(String maker, Map<String, Object> body) {
        return submit(maker, UUID.randomUUID().toString(), body);
    }

    protected Response submit(String maker, String idempotencyKey, Map<String, Object> body) {
        return as(maker, "MAKER").header("Idempotency-Key", idempotencyKey).body(body).post("/api/v1/transfers");
    }

    /** Submits a valid transfer and returns its id. */
    protected String newTransfer(String maker, long amountMinor) {
        return submit(maker, body(amountMinor)).then().statusCode(202).extract().path("transferId");
    }

    protected List<JsonNode> events(String transferId) {
        return jdbc.queryForList("SELECT payload::text FROM outbox WHERE key = ? AND topic = ? ORDER BY id",
                String.class, transferId, Topics.TRANSFER_EVENTS).stream().map(this::json).toList();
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
}
