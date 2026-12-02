package com.guardianservices.payments.api.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** {@code payments.idempotency.*}. */
@ConfigurationProperties(prefix = "payments.idempotency")
public record IdempotencyProperties(@DefaultValue("24h") Duration ttl) {
}
