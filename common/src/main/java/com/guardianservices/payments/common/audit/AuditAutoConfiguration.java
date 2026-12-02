package com.guardianservices.payments.common.audit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.guardianservices.payments.common.CommonAutoConfiguration;
import com.guardianservices.payments.common.outbox.OutboxWriter;
import com.guardianservices.payments.common.security.PaymentsSecurityProperties;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.autoconfigure.jdbc.JdbcClientAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The hash-chained audit log (SECURITY A7, ADR-0009), available to every service that has a database and an outbox.
 * Each service keeps the chain in its own {@code audit_log} table (a migration per service) and exposes
 * {@code GET /api/v1/audit/verify} to OPS.
 */
@AutoConfiguration(after = {CommonAutoConfiguration.class, JdbcClientAutoConfiguration.class})
@ConditionalOnBean(JdbcClient.class)
@EnableConfigurationProperties(PaymentsSecurityProperties.class)
public class AuditAutoConfiguration {

    @Bean
    public AuditService auditService(JdbcClient jdbc, ObjectMapper mapper, ObjectProvider<OutboxWriter> outbox,
            PaymentsSecurityProperties security, Environment env) {
        // a service without an outbox (reconciliation) still keeps the chain, it just publishes nothing to Kafka
        return new AuditService(jdbc, mapper, outbox.getIfAvailable(), security, env.getProperty("spring.application.name", "service"));
    }

    @Bean
    public AuditVerifier auditVerifier(JdbcClient jdbc, ObjectMapper mapper) {
        return new AuditVerifier(jdbc, mapper);
    }

    @Bean
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    public AuditController auditController(AuditVerifier verifier) {
        return new AuditController(verifier);
    }
}
