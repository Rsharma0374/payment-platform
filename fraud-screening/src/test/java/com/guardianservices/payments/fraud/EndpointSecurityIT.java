package com.guardianservices.payments.fraud;

import static org.assertj.core.api.Assertions.assertThat;

import com.guardianservices.payments.fraud.support.FraudIntegrationTest;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/** SECURITY.md A11: no endpoint is reachable without a valid token, except /actuator/health. */
class EndpointSecurityIT extends FraudIntegrationTest {

    @Autowired @Qualifier("requestMappingHandlerMapping") RequestMappingHandlerMapping mappings;

    @Test
    void everyMappedEndpointRejectsAnonymousCallers() {
        Set<String> probed = new LinkedHashSet<>();
        for (Map.Entry<RequestMappingInfo, HandlerMethod> entry : mappings.getHandlerMethods().entrySet()) {
            var info = entry.getKey();
            Set<RequestMethod> methods = info.getMethodsCondition().getMethods();
            for (String pattern : info.getPathPatternsCondition().getPatternValues()) {
                String path = pattern.replaceAll("\\{[^/]+}", UUID.randomUUID().toString());
                for (RequestMethod verb : methods.isEmpty() ? Set.of(RequestMethod.GET) : methods) {
                    assertThat(api().request(verb.name(), path).statusCode())
                            .as("%s %s without a token", verb, path).isEqualTo(401);
                    probed.add(verb + " " + pattern);
                }
            }
        }
        long own = mappings.getHandlerMethods().values().stream()
                .filter(h -> h.getBeanType().isAnnotationPresent(RestController.class)
                        && h.getBeanType().getPackageName().startsWith("com.guardianservices.payments.fraud")).count();
        assertThat(own).isEqualTo(11);
        assertThat(probed).contains("GET /api/v1/fraud/holds", "POST /api/v1/fraud/holds/{id}/release",
                "POST /api/v1/fraud/admin/rule-changes", "POST /api/v1/fraud/admin/changes/{id}/approve");
    }

    @Test
    void everyOwnEndpointHasAMethodLevelRoleCheck() {
        mappings.getHandlerMethods().values().stream()
                .filter(h -> h.getBeanType().getPackageName().startsWith("com.guardianservices.payments.fraud"))
                .forEach(h -> assertThat(h.hasMethodAnnotation(PreAuthorize.class))
                        .as("%s needs @PreAuthorize", h).isTrue());
    }

    @Test
    void onlyHealthIsAnonymous() {
        api().get("/actuator/health").then().statusCode(200);
        for (String path : new String[] {"/actuator/prometheus", "/actuator/metrics", "/actuator/info", "/v3/api-docs",
                "/swagger-ui.html"}) {
            assertThat(api().get(path).statusCode()).as(path).isEqualTo(401);
        }
    }

    @Test
    void aTokenInTheQueryStringIsIgnored() {
        api().get("/api/v1/fraud/holds?access_token=" + com.guardianservices.payments.fraud.support.TestEnv
                .token("c", "CHECKER")).then().statusCode(401);
    }
}
