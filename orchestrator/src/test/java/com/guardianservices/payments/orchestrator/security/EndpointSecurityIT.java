package com.guardianservices.payments.orchestrator.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

import com.guardianservices.payments.orchestrator.support.SagaIntegrationTest;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpMethod;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/** SECURITY.md A11: no endpoint is reachable without a valid token, and every controller method names its role. */
@org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
class EndpointSecurityIT extends SagaIntegrationTest {

    @Autowired MockMvc mvc;
    @Autowired @Qualifier("requestMappingHandlerMapping") RequestMappingHandlerMapping mappings;

    private boolean isOwn(HandlerMethod h) {
        return h.getBeanType().getName().startsWith("com.guardianservices.payments");
    }

    @Test
    void everyMappedEndpointRejectsAnonymousCallers() throws Exception {
        Set<String> probed = new LinkedHashSet<>();
        for (Map.Entry<RequestMappingInfo, HandlerMethod> entry : mappings.getHandlerMethods().entrySet()) {
            if (!isOwn(entry.getValue())) {
                continue;
            }
            Set<RequestMethod> methods = entry.getKey().getMethodsCondition().getMethods();
            for (String pattern : entry.getKey().getPathPatternsCondition().getPatternValues()) {
                String path = pattern.replaceAll("\\{[^/]+}", UUID.randomUUID().toString());
                for (RequestMethod verb : methods.isEmpty() ? Set.of(RequestMethod.GET) : methods) {
                    int status = mvc.perform(request(HttpMethod.valueOf(verb.name()), path)).andReturn()
                            .getResponse().getStatus();
                    assertThat(status).as("%s %s without a token", verb, path).isEqualTo(401);
                    probed.add(verb + " " + pattern);
                }
            }
        }
        // guard against a vacuous pass
        assertThat(probed).hasSizeGreaterThanOrEqualTo(3);
        assertThat(probed).contains("GET /api/v1/ops/dlq/{topic}", "POST /api/v1/ops/dlq/{topic}/replay");
    }

    @Test
    void everyControllerMethodIsGuardedByAMethodLevelRoleCheck() {
        mappings.getHandlerMethods().values().stream().filter(this::isOwn)
                .forEach(h -> assertThat(h.hasMethodAnnotation(PreAuthorize.class))
                        .as("%s needs @PreAuthorize", h).isTrue());
    }

    @Test
    void aTokenInTheQueryStringIsNotAnAuthenticationMethod() throws Exception {
        int status = mvc.perform(request(HttpMethod.GET, "/api/v1/ops/dlq/payments.transfer.events?access_token=eyJhbGciOiJSUzI1NiJ9.e30.x"))
                .andReturn().getResponse().getStatus();
        assertThat(status).isEqualTo(401);
    }
}
