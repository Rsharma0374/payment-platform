package com.guardianservices.payments.api.transfer;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** {@code payments_transfers_total{status}}: counted only once the status change has committed. */
@Component
public class TransferMetrics {

    private final MeterRegistry meters;

    public TransferMetrics(MeterRegistry meters) {
        this.meters = meters;
    }

    public void statusSet(TransferStatus status) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                meters.counter("payments.transfers", "status", status.name()).increment();
            }
        });
    }
}
