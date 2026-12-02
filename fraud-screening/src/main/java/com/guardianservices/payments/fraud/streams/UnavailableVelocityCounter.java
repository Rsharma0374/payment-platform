package com.guardianservices.payments.fraud.streams;

import com.guardianservices.payments.fraud.rules.DependencyUnavailableException;
import com.guardianservices.payments.fraud.rules.VelocityCounter;
import java.time.Instant;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Stand-in when the velocity stream is switched off ({@code payments.fraud.streams.enabled=false}). It never
 * guesses a count: asking it fails, so a screening needing velocity is retried instead of silently approved.
 */
@Component
@ConditionalOnProperty(name = "payments.fraud.streams.enabled", havingValue = "false")
public class UnavailableVelocityCounter implements VelocityCounter {

    @Override
    public int recentCount(String debtorAccount, Instant now) {
        throw new DependencyUnavailableException("The velocity stream is disabled");
    }
}
