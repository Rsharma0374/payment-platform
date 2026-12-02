package com.guardianservices.payments.orchestrator.saga;

import com.guardianservices.payments.orchestrator.saga.repository.SagaRepository;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** {@code saga_active}, {@code saga_step_duration_seconds{step}} (ARCHITECTURE section 15) and failure counters. */
@Component
public class SagaMetrics {

    private final MeterRegistry meters;

    public SagaMetrics(MeterRegistry meters, SagaRepository sagas) {
        this.meters = meters;
        Gauge.builder("saga.active", sagas, SagaRepository::countActive)
                .description("Sagas that are not in a terminal state").register(meters);
    }

    public void stepFinished(SagaStep step, Duration took) {
        afterCommit(() -> Timer.builder("saga.step.duration").description("Command issued until its reply")
                .tag("step", step.name()).register(meters).record(took));
    }

    public void sagaEnded(SagaStatus status) {
        afterCommit(() -> meters.counter("saga.ended", "status", status.name()).increment());
    }

    public void commandResent() {
        afterCommit(() -> meters.counter("saga.command.resent").increment());
    }

    private void afterCommit(Runnable action) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            action.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                action.run();
            }
        });
    }
}
