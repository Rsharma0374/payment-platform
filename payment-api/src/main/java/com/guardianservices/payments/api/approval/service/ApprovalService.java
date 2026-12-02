package com.guardianservices.payments.api.approval.service;

import com.guardianservices.payments.api.approval.repository.ApprovalRepository;
import com.guardianservices.payments.common.audit.AuditService;
import com.guardianservices.payments.api.transfer.TransferEvents;
import com.guardianservices.payments.api.transfer.TransferMetrics;
import com.guardianservices.payments.api.transfer.TransferRow;
import com.guardianservices.payments.api.transfer.TransferStatus;
import com.guardianservices.payments.api.transfer.dto.TransferResponse;
import com.guardianservices.payments.api.transfer.repository.TransferRepository;
import com.guardianservices.payments.common.errors.ErrorCode;
import com.guardianservices.payments.common.errors.PaymentsException;
import com.guardianservices.payments.common.ids.Ids;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Maker-checker workflow (ARCHITECTURE section 10). The checker is compared to the maker on the token subject. */
@Slf4j
@Service
public class ApprovalService {

    private static final int EXPIRY_BATCH = 100;

    private final TransferRepository transfers;
    private final ApprovalRepository approvals;
    private final AuditService audit;
    private final TransferEvents events;
    private final TransferMetrics metrics;

    public ApprovalService(TransferRepository transfers, ApprovalRepository approvals, AuditService audit,
                           TransferEvents events, TransferMetrics metrics) {
        this.transfers = transfers;
        this.approvals = approvals;
        this.audit = audit;
        this.events = events;
        this.metrics = metrics;
    }

    /** Writes the approval row, the new status and the TransferAccepted outbox row atomically. */
    @Transactional
    public TransferResponse approve(UUID transferId, Authentication checker) {
        TransferRow before = lockForDecision(transferId, checker);
        approvals.insert(Ids.newId(), transferId, checker.getName(), "APPROVED", null);
        transfers.updateStatus(transferId, TransferStatus.ACCEPTED, null);
        TransferRow after = transfers.find(transferId).orElseThrow();
        audit.record(checker.getName(), "TRANSFER_APPROVED", "TRANSFER", transferId.toString(),
                events.snapshot(before), events.snapshot(after));
        events.transferAccepted(after, checker.getName());
        metrics.statusSet(TransferStatus.ACCEPTED);
        log.info("Transfer {} approved by {}", transferId, checker.getName());
        return TransferResponse.of(after);
    }

    @Transactional
    public TransferResponse reject(UUID transferId, String reason, Authentication checker) {
        TransferRow before = lockForDecision(transferId, checker);
        approvals.insert(Ids.newId(), transferId, checker.getName(), "REJECTED", reason);
        transfers.updateStatus(transferId, TransferStatus.REJECTED, reason);
        TransferRow after = transfers.find(transferId).orElseThrow();
        audit.record(checker.getName(), "TRANSFER_REJECTED", "TRANSFER", transferId.toString(),
                events.snapshot(before), events.snapshot(after));
        metrics.statusSet(TransferStatus.REJECTED);
        log.info("Transfer {} rejected by {}", transferId, checker.getName());
        return TransferResponse.of(after);
    }

    /** Expires pending approvals whose window elapsed. Runs every minute; returns how many were expired. */
    @Scheduled(fixedDelayString = "${payments.approval.expiry-poll-interval:60s}")
    @Transactional
    public int expirePending() {
        List<UUID> ids = transfers.lockExpiredPending(EXPIRY_BATCH);
        for (UUID id : ids) {
            TransferRow before = transfers.find(id).orElseThrow();
            transfers.updateStatus(id, TransferStatus.EXPIRED, "Approval window elapsed");
            TransferRow after = transfers.find(id).orElseThrow();
            audit.record("system:expiry", "TRANSFER_EXPIRED", "TRANSFER", id.toString(), events.snapshot(before),
                    events.snapshot(after));
            metrics.statusSet(TransferStatus.EXPIRED);
        }
        if (!ids.isEmpty()) {
            log.info("Expired {} pending approvals", ids.size());
        }
        return ids.size();
    }

    private TransferRow lockForDecision(UUID transferId, Authentication checker) {
        TransferRow t = transfers.findForUpdate(transferId)
                .orElseThrow(() -> new PaymentsException(ErrorCode.NOT_FOUND, "Transfer not found"));
        if (checker.getName().equals(t.makerUserId())) {
            throw new PaymentsException(ErrorCode.MAKER_CHECKER_VIOLATION,
                    "A transfer must be decided by a different user than the one who submitted it");
        }
        if (t.status() != TransferStatus.PENDING_APPROVAL) {
            throw new PaymentsException(ErrorCode.INVALID_STATE, "Transfer is " + t.status() + ", not pending approval");
        }
        if (t.expiresAt() != null && t.expiresAt().isBefore(Instant.now())) {
            throw new PaymentsException(ErrorCode.INVALID_STATE, "The approval window for this transfer has expired");
        }
        return t;
    }
}
