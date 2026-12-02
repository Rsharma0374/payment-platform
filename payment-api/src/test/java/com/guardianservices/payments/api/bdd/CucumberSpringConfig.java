package com.guardianservices.payments.api.bdd;

import com.guardianservices.payments.api.support.TestEnv;
import io.cucumber.spring.CucumberContextConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Boots the real application once for all scenarios: Testcontainers Postgres + Redis, WireMock JWKS. */
@CucumberContextConfiguration
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.kafka.bootstrap-servers=localhost:1",
        "spring.kafka.producer.properties.max.block.ms=500",
        "spring.kafka.listener.auto-startup=false",
        "payments.outbox.poll-interval=1h",
        "payments.approval.expiry-poll-interval=1h"})
public class CucumberSpringConfig {

    @DynamicPropertySource
    static void environment(DynamicPropertyRegistry registry) {
        TestEnv.register(registry);
    }
}
