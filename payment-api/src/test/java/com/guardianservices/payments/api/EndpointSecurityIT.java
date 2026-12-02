package com.guardianservices.payments.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.guardianservices.payments.api.support.PaymentApiTest;
import io.restassured.response.Response;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/** SECURITY.md A11: no endpoint is reachable without a valid token, except /actuator/health. */
class EndpointSecurityIT extends PaymentApiTest {

    @Autowired @Qualifier("requestMappingHandlerMapping") RequestMappingHandlerMapping mappings;

    @Test
    void everyMappedEndpointRejectsAnonymousCallers() {
        Set<String> probed = new LinkedHashSet<>();
        for (Map.Entry<RequestMappingInfo, HandlerMethod> entry : mappings.getHandlerMethods().entrySet()) {
            var info = entry.getKey();
            Set<String> patterns = info.getPathPatternsCondition().getPatternValues();
            Set<org.springframework.web.bind.annotation.RequestMethod> methods = info.getMethodsCondition().getMethods();
            for (String pattern : patterns) {
                String path = pattern.replaceAll("\\{[^/]+}", UUID.randomUUID().toString());
                var verbs = methods.isEmpty() ? Set.of(org.springframework.web.bind.annotation.RequestMethod.GET)
                        : methods;
                for (var verb : verbs) {
                    Response res = api().request(verb.name(), path);
                    assertThat(res.statusCode()).as("%s %s without a token", verb, path).isEqualTo(401);
                    probed.add(verb + " " + pattern);
                }
            }
        }
        // guard against a vacuous pass: the application's own controllers must all have been probed
        long ownEndpoints = mappings.getHandlerMethods().values().stream()
                .filter(h -> h.getBeanType().isAnnotationPresent(RestController.class)
                        && h.getBeanType().getPackageName().startsWith("com.guardianservices.payments.api")).count();
        assertThat(ownEndpoints).isEqualTo(5);   // the audit-verify controller now lives in common
        assertThat(probed).contains("POST /api/v1/transfers", "GET /api/v1/transfers/{id}",
                "POST /api/v1/transfers/{id}/approve", "GET /api/v1/audit/verify");
    }

    @Test
    void everyOwnEndpointIsGuardedByAMethodLevelRoleCheck() {
        mappings.getHandlerMethods().values().stream()
                .filter(h -> h.getBeanType().getPackageName().startsWith("com.guardianservices.payments.api"))
                .forEach(h -> assertThat(h.hasMethodAnnotation(
                        org.springframework.security.access.prepost.PreAuthorize.class))
                        .as("%s needs @PreAuthorize", h).isTrue());
    }

    @Test
    void onlyHealthIsAnonymousAndLeaksNoDetails() {
        api().get("/actuator/health").then().statusCode(200);
        assertThat(api().get("/actuator/health").asString()).doesNotContain("components").doesNotContain("db");
        for (String path : new String[] {"/actuator/prometheus", "/actuator/metrics", "/actuator/info",
                "/actuator/env", "/v3/api-docs", "/swagger-ui.html"}) {
            assertThat(api().get(path).statusCode()).as(path).isEqualTo(401);
        }
    }

    @Test
    void withoutASeparateManagementPortActuatorBeyondHealthIsAdminOnly() {
        for (String path : new String[] {"/actuator/prometheus", "/actuator/metrics", "/actuator/info"}) {
            assertThat(as(user("m"), "MAKER").get(path).statusCode()).as("MAKER " + path).isEqualTo(403);
            assertThat(as(user("o"), "OPS").get(path).statusCode()).as("OPS " + path).isEqualTo(403);
            assertThat(as(user("c"), "CHECKER").get(path).statusCode()).as("CHECKER " + path).isEqualTo(403);
            assertThat(as(user("a"), "ADMIN").get(path).statusCode()).as("ADMIN " + path).isEqualTo(200);
        }
        assertThat(api().get("/actuator/prometheus").statusCode()).isEqualTo(401);
        // endpoints that are not exposed stay unreachable even for ADMIN
        assertThat(as(user("a"), "ADMIN").get("/actuator/env").statusCode()).isEqualTo(404);
    }

    @Test
    void responsesAreNotCacheable() {
        Response res = as(user("maker"), "MAKER").get("/api/v1/transfers");
        assertThat(res.header("Cache-Control")).contains("no-store");
        assertThat(res.header("X-Content-Type-Options")).isEqualTo("nosniff");
    }

    // ---- SECURITY A4 / A11: request hygiene

    @Test
    void aBodyOverSixtyFourKilobytesIsRefusedWith413AndNothingIsCreated() {
        String maker = user("maker");
        int before = count("SELECT count(*) FROM transfers");
        String huge = "{\"endToEndId\":\"E-1\",\"debtorAccount\":\"ACC-1001\",\"creditorAccount\":\"ACC-1002\","
                + "\"instructedAmount\":{\"minorUnits\":100,\"currency\":\"INR\"},\"remittanceInfo\":\""
                + "x".repeat(70 * 1024) + "\"}";
        Response res = as(maker, "MAKER").header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType("application/json").body(huge).post("/api/v1/transfers");
        assertThat(res.statusCode()).isEqualTo(413);
        assertThat(res.contentType()).startsWith("application/problem+json");
        assertThat(res.<String>path("code")).isEqualTo("PAYLOAD_TOO_LARGE");
        assertThat(count("SELECT count(*) FROM transfers")).isEqualTo(before);
        // an ordinary request from the same user still works
        assertThat(submit(maker, body(100)).statusCode()).isEqualTo(202);
    }

    @Test
    void corsNeverEchoesAnArbitraryOrigin() {
        String evil = "https://evil.example";
        Response preflight = api().header("Origin", evil).header("Access-Control-Request-Method", "POST")
                .header("Access-Control-Request-Headers", "authorization,content-type").options("/api/v1/transfers");
        assertThat(preflight.header("Access-Control-Allow-Origin")).isNull();
        assertThat(preflight.header("Access-Control-Allow-Credentials")).isNull();

        Response actual = as(user("maker"), "MAKER").header("Origin", evil).get("/api/v1/transfers");
        assertThat(actual.header("Access-Control-Allow-Origin")).isNull();
        assertThat(actual.header("Access-Control-Allow-Credentials")).isNull();
    }

    @Test
    void forwardedHeadersFromAnUntrustedPeerNeverReachTheAuditLog() {
        String maker = user("maker");
        Response res = as(maker, "MAKER").header("X-Forwarded-For", "6.6.6.6").header("X-Real-IP", "7.7.7.7")
                .header("Idempotency-Key", UUID.randomUUID().toString()).contentType("application/json")
                .body(body(100)).post("/api/v1/transfers");
        assertThat(res.statusCode()).isEqualTo(202);
        String id = res.path("transferId");
        String ip = jdbc.queryForObject(
                "SELECT client_ip FROM audit_log WHERE resource_id = ? AND action = 'TRANSFER_SUBMITTED'",
                String.class, id);
        assertThat(ip).isNotIn("6.6.6.6", "7.7.7.7");
    }
}
