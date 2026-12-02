package com.guardianservices.payments.api.status;

import com.guardianservices.payments.common.audit.AuditService;
import com.guardianservices.payments.api.transfer.TransferEvents;
import com.guardianservices.payments.api.transfer.TransferMetrics;
import com.guardianservices.payments.api.transfer.TransferRow;
import com.guardianservices.payments.api.transfer.TransferStatus;
import com.guardianservices.payments.api.transfer.repository.TransferRepository;
import com.guardianservices.payments.common.events.EventEnvelope;
import com.guardianservices.payments.common.outbox.ProcessedMessages;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * payment-api is the only writer of {@code transfer.status}; it applies the orchestrator's
 * {@code TransferStatusChanged} events here, once per event id.
 */
@Slf4j
@Service
public class StatusUpdateService {

    private final TransferRepository transfers;
    private final ProcessedMessages processed;
    private final AuditService audit;
    private final TransferEvents events;
    private final TransferMetrics metrics;

    public StatusUpdateService(TransferRepository transfers, ProcessedMessages processed, AuditService audit,
                               TransferEvents events, TransferMetrics metrics) {
        this.transfers = transfers;
        this.processed = processed;
        this.audit = audit;
        this.events = events;
        this.metrics = metrics;
    }

    @Transactional
    public void apply(EventEnvelope event) {
        if (!"TransferStatusChanged".equals(event.type()) || event.eventId() == null || event.transferId() == null
                || event.payload() == null || !event.payload().hasNonNull("status")) {
            throw new IllegalArgumentException("Not a valid TransferStatusChanged event");
        }
        TransferStatus target = parse(event.payload().get("status").asText());
        if (!target.isReportableByOrchestrator()) {
            throw new IllegalArgumentException("Status " + target + " cannot be reported by the orchestrator");
        }
        if (!processed.firstTime(ProcessedMessages.Table.EVENTS, event.eventId())) {
            log.info("Duplicate status event {} ignored", event.eventId());
            return;
        }
        UUID id = UUID.fromString(event.transferId());
        TransferRow current = transfers.findForUpdate(id)
                .orElseThrow(() -> new IllegalStateException("Status event for unknown transfer " + id));
        if (current.status().isTerminal() || current.status() == TransferStatus.PENDING_APPROVAL
                || current.status() == target) {
            log.warn("Status {} for transfer {} ignored: transfer is {}", target, id, current.status());
            return;
        }
        String reason = event.payload().hasNonNull("reason") ? event.payload().get("reason").asText() : null;
        transfers.updateStatus(id, target, reason);
        TransferRow updated = transfers.find(id).orElseThrow();
        audit.record("system:orchestrator", "TRANSFER_STATUS_CHANGED", "TRANSFER", id.toString(),
                events.snapshot(current), events.snapshot(updated));
        metrics.statusSet(target);
    }

    private static TransferStatus parse(String status) {
        try {
            return TransferStatus.valueOf(status);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Unknown transfer status", e);
        }
    }
}
