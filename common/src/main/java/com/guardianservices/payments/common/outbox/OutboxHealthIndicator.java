package com.guardianservices.payments.common.outbox;

import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.boot.actuate.health.Status;

/**
 * ARCHITECTURE section 14: when Kafka is unavailable the outbox buffers and the relay backs off, so the service is
 * DEGRADED, not DOWN. It still accepts and records work; nothing is lost. (Status order is set in payments-common.yml.)
 */
public class OutboxHealthIndicator implements HealthIndicator {

    public static final Status DEGRADED = new Status("DEGRADED", "Kafka unreachable; the outbox is buffering");

    private final OutboxRelay relay;

    public OutboxHealthIndicator(OutboxRelay relay) {
        this.relay = relay;
    }

    @Override
    public Health health() {
        return relay.isDegraded() ? Health.status(DEGRADED).withDetail("consecutiveFailures", relay.consecutiveFailures())
                .build() : Health.up().build();
    }
}
