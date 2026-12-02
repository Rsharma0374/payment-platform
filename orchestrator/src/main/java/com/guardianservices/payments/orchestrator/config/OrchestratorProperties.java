package com.guardianservices.payments.orchestrator.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** {@code payments.orchestrator.*} (ARCHITECTURE section 5.2). */
@ConfigurationProperties(prefix = "payments.orchestrator")
public record OrchestratorProperties(
        @DefaultValue("60s") Duration commandTimeout,
        @DefaultValue("30s") Duration sweepInterval,
        @DefaultValue("5") int maxCommandAttempts,
        @DefaultValue("90d") Duration archiveAfter,
        @DefaultValue("500") int archiveBatch) {
}
