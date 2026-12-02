package com.guardianservices.payments.ledger.config;

import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** {@code payments.ledger.*}. */
@ConfigurationProperties(prefix = "payments.ledger")
public record LedgerProperties(Map<String, String> inFlightAccounts, Integer maxAttempts) {

    public LedgerProperties {
        inFlightAccounts = inFlightAccounts == null || inFlightAccounts.isEmpty()
                ? Map.of("INR", "ACC-900001") : Map.copyOf(inFlightAccounts);
        maxAttempts = maxAttempts == null ? Integer.valueOf(3) : maxAttempts;
    }

    public String inFlightAccount(String currency) {
        return inFlightAccounts.get(currency);
    }
}
