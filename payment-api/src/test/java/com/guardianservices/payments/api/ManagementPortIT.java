package com.guardianservices.payments.api;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

import com.guardianservices.payments.api.support.TestEnv;
import io.restassured.response.Response;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * SECURITY A3/A8: actuator metrics are served on a separate loopback management port without a token (that is what
 * Prometheus scrapes); the public port exposes only /health. And ARCHITECTURE section 14: Kafka down -> DEGRADED.
 */
@org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "management.server.port=0",
        "management.server.address=127.0.0.1",
        "spring.kafka.bootstrap-servers=localhost:1",
        "spring.kafka.producer.properties.max.block.ms=300",
        "spring.kafka.listener.auto-startup=false",
        "payments.approval.expiry-poll-interval=1h"})
class ManagementPortIT {

    @LocalServerPort int port;
    @LocalManagementPort int managementPort;
    @Autowired JdbcTemplate jdbc;

    @DynamicPropertySource
    static void environment(DynamicPropertyRegistry registry) {
        TestEnv.register(registry);
    }

    private Response management(String path) {
        return given().port(managementPort).get(path);
    }

    private Response publicPort(String path, String token) {
        var spec = given().port(port);
        return (token == null ? spec : spec.auth().oauth2(token)).get(path);
    }

    @Test
    void thereAreTwoDifferentPorts() {
        assertThat(managementPort).isNotEqualTo(port);
    }

    @Test
    void metricsAreServedOnTheManagementPortWithoutAToken() {
        Response prometheus = management("/actuator/prometheus");
        assertThat(prometheus.statusCode()).isEqualTo(200);
        assertThat(prometheus.asString()).contains("jvm_memory_used_bytes").contains("outbox_pending")
                .contains("http_server_requests")
                // circuit-breaker and bulkhead state are exported (ARCHITECTURE section 14, Payments overview dashboard)
                .contains("resilience4j_circuitbreaker_state").contains("resilience4j_bulkhead_available_concurrent_calls");
        assertThat(management("/actuator/metrics").statusCode()).isEqualTo(200);
        assertThat(management("/actuator/health").statusCode()).isEqualTo(200);
    }

    @Test
    void onlyTheMonitoringEndpointsExistThereNothingSensitive() {
        for (String endpoint : new String[] {"env", "beans", "configprops", "heapdump", "threaddump", "loggers",
                "mappings", "shutdown", "httpexchanges", "conditions"}) {
            assertThat(management("/actuator/" + endpoint).statusCode()).as(endpoint).isIn(404, 401, 403);
        }
        // and none of the application's API is served on the management port
        assertThat(management("/api/v1/transfers").statusCode()).isIn(404, 401, 403);
    }

    @Test
    void thePublicPortHasNoActuatorMetricsAtAll() {
        assertThat(publicPort("/actuator/prometheus", null).statusCode()).isEqualTo(401);
        assertThat(publicPort("/actuator/prometheus", TestEnv.token("m1", "MAKER")).statusCode()).isIn(403, 404);
        assertThat(publicPort("/actuator/prometheus", TestEnv.token("a1", "ADMIN")).statusCode()).isEqualTo(404);
        // with a separate management port the public port serves no /actuator at all, /health included:
        // probes and Prometheus use the management port
        assertThat(publicPort("/actuator/health", null).statusCode()).isEqualTo(404);
    }

    @Test
    void whenKafkaIsUnreachableTheServiceIsDegradedNotDownAndStillLive() throws Exception {
        jdbc.update("INSERT INTO outbox (event_id, topic, key, payload) VALUES (?, 'payments.audit', ?, '{}'::jsonb)",
                UUID.randomUUID(), "degraded-" + UUID.randomUUID());
        try {
            String status = "";
            for (int i = 0; i < 60 && !"DEGRADED".equals(status); i++) {
                Thread.sleep(250);
                status = management("/actuator/health").path("status");
            }
            Response health = management("/actuator/health");
            assertThat(health.<String>path("status")).isEqualTo("DEGRADED");
            assertThat(health.statusCode()).isEqualTo(200);                       // still serving: not 503
            assertThat(health.asString()).doesNotContain("consecutiveFailures");   // no details on a health URL
            // liveness is unaffected: an orchestrator must not restart a pod just because Kafka is away
            assertThat(management("/actuator/health/liveness").<String>path("status")).isEqualTo("UP");
        } finally {
            jdbc.update("DELETE FROM outbox WHERE key LIKE 'degraded-%'");
        }
    }
}
