package com.guardianservices.payments.api.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** {@code payments.approval.*} (ARCHITECTURE section 10). */
@ConfigurationProperties(prefix = "payments.approval")
public record ApprovalProperties(
        @DefaultValue("10000000") long thresholdMinorUnits,
        @DefaultValue("24h") Duration expiry,
        @DefaultValue("60s") Duration expiryPollInterval) {
}
