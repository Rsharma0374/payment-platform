package com.guardianservices.payments.common.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.health.Status;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

/** ARCHITECTURE section 14: Kafka down -> the outbox buffers, the relay backs off, health is DEGRADED not DOWN. */
class OutboxHealthTest {

    @SuppressWarnings("unchecked")
    private final KafkaTemplate<String, String> kafka = mock(KafkaTemplate.class);
    private final TransactionTemplate tx = mock(TransactionTemplate.class);
    private final OutboxRelay relay = new OutboxRelay(mock(JdbcTemplate.class), tx, kafka, new SimpleMeterRegistry());
    private final OutboxHealthIndicator indicator = new OutboxHealthIndicator(relay);

    @Test
    void aHealthyRelayIsUp() {
        when(tx.execute(any(TransactionCallback.class))).thenReturn(0);
        relay.poll();
        assertThat(relay.isDegraded()).isFalse();
        assertThat(indicator.health().getStatus()).isEqualTo(Status.UP);
    }

    @Test
    void aRelayThatCannotPublishIsDegradedNeverDown() {
        when(tx.execute(any(TransactionCallback.class))).thenThrow(new IllegalStateException("Kafka publish failed"));
        relay.poll();

        assertThat(relay.isDegraded()).isTrue();
        assertThat(relay.consecutiveFailures()).isEqualTo(1);
        assertThat(indicator.health().getStatus()).isEqualTo(OutboxHealthIndicator.DEGRADED);
        assertThat(indicator.health().getStatus()).isNotEqualTo(Status.DOWN);
        assertThat(indicator.health().getDetails()).containsEntry("consecutiveFailures", 1L);
    }

    @Test
    void theRelayBacksOffInsteadOfHammeringAndRecoversToUp() throws Exception {
        when(tx.execute(any(TransactionCallback.class))).thenThrow(new IllegalStateException("down"));
        relay.poll();
        relay.poll();                                   // inside the 200 ms backoff: skipped, not counted again
        relay.poll();
        assertThat(relay.consecutiveFailures()).isEqualTo(1);

        Thread.sleep(260);                              // backoff elapsed: tries again, fails again, doubles the wait
        relay.poll();
        assertThat(relay.consecutiveFailures()).isEqualTo(2);

        when(tx.execute(any(TransactionCallback.class))).thenReturn(0);
        Thread.sleep(460);                              // 400 ms backoff elapsed; Kafka is back
        relay.poll();
        assertThat(relay.isDegraded()).isFalse();
        assertThat(indicator.health().getStatus()).isEqualTo(Status.UP);
    }
}
