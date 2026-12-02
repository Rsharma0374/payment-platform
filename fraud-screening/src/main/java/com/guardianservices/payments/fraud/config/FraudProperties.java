package com.guardianservices.payments.fraud.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** {@code payments.fraud.*} (README configuration table). */
@ConfigurationProperties(prefix = "payments.fraud")
public record FraudProperties(@DefaultValue Velocity velocity) {

    public record Velocity(@DefaultValue("5") int maxPerMinute) {
    }
}
