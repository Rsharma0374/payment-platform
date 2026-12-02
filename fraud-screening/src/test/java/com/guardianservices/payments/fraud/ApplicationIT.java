package com.guardianservices.payments.fraud;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Boots the service against a real Postgres: Flyway V1 must apply, Hibernate validation must pass,
 * health must be UP, and default-deny must hold (SECURITY.md A11: no endpoint reachable without a token
 * except /actuator/health).
 */
@Testcontainers
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                // this test uses a plain Postgres whose only role is the container user, standing in for the app role
                "spring.flyway.placeholders.app_role=test",
                "management.health.redis.enabled=false",
                "spring.data.redis.repositories.enabled=false",
                "spring.kafka.bootstrap-servers=localhost:1",
                "payments.fraud.streams.enabled=false",
                "spring.kafka.producer.properties.max.block.ms=500"
        })
class ApplicationIT {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired
    TestRestTemplate rest;

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void healthIsUpAndExposesNoDetails() {
        ResponseEntity<String> res = rest.getForEntity("/actuator/health", String.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(res.getBody()).contains("\"status\":\"UP\"").doesNotContain("components");
    }

    @Test
    void flywayCreatedTheServiceTables() {
        List<String> expected = List.of("rules", "sanctions_list", "decisions", "holds", "processed_commands", "outbox");
        List<String> actual = jdbc.queryForList(
                "SELECT table_name FROM information_schema.tables WHERE table_schema = 'public'", String.class);
        assertThat(actual).containsAll(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/api/v1/transfers", "/api/v1/accounts/ACC-1001/balance", "/actuator/prometheus",
            "/actuator/metrics", "/actuator/info", "/v3/api-docs", "/swagger-ui.html", "/does-not-exist"})
    void everythingExceptHealthRequiresAToken(String path) {
        ResponseEntity<String> res = rest.getForEntity(path, String.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(res.getBody()).doesNotContain("Exception").doesNotContain("at com.");
    }

    @Test
    void tokenInQueryStringIsIgnored() {
        ResponseEntity<String> res = rest.getForEntity("/api/v1/transfers?access_token=abc.def.ghi", String.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void garbageBearerTokenIsRejected() {
        var headers = new org.springframework.http.HttpHeaders();
        headers.setBearerAuth("not-a-jwt");
        ResponseEntity<String> res = rest.exchange("/api/v1/transfers", org.springframework.http.HttpMethod.GET,
                new org.springframework.http.HttpEntity<>(headers), String.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void correlationIdIsGeneratedAndEchoed() {
        ResponseEntity<String> res = rest.getForEntity("/actuator/health", String.class);
        assertThat(res.getHeaders().getFirst("X-Correlation-Id")).isNotBlank();
    }
}
