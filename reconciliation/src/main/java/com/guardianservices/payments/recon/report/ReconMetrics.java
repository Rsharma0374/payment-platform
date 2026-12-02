package com.guardianservices.payments.recon.report;

import com.guardianservices.payments.recon.matching.BreakType;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * {@code recon_breaks_total{type}} counts breaks as they are first detected; {@code recon_open_breaks{type}} is the
 * number not yet resolved, which is what the Grafana alert watches ("alert if > 0 after a run").
 */
@Component
public class ReconMetrics {

    private final MeterRegistry meters;

    public ReconMetrics(MeterRegistry meters, BreakRepository breaks) {
        this.meters = meters;
        for (BreakType type : BreakType.values()) {
            Gauge.builder("recon.open.breaks", () -> breaks.countNotResolved(type.name()))
                    .description("Breaks that are not yet resolved").tag("type", type.name()).register(meters);
        }
    }

    public void breakDetected(BreakType type) {
        afterCommit(() -> meters.counter("recon.breaks", "type", type.name()).increment());
    }

    public void runFinished(String status) {
        afterCommit(() -> meters.counter("recon.runs", "status", status).increment());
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
