package com.guardianservices.payments.ledger.adjustment.service;

import com.guardianservices.payments.common.errors.ErrorCode;
import com.guardianservices.payments.common.errors.PaymentsException;
import com.guardianservices.payments.common.ids.Ids;
import com.guardianservices.payments.ledger.account.repository.AccountRepository;
import com.guardianservices.payments.ledger.adjustment.dto.AdjustmentRequest;
import com.guardianservices.payments.ledger.adjustment.dto.AdjustmentResponse;
import com.guardianservices.payments.ledger.adjustment.repository.AdjustmentRepository;
import com.guardianservices.payments.ledger.journal.JournalKind;
import com.guardianservices.payments.ledger.journal.JournalService;
import com.guardianservices.payments.ledger.journal.PostingLine;
import java.util.Currency;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.guardianservices.payments.common.audit.AuditService;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Four-eyes manual adjustments: one OPS user requests, a different OPS user approves (ARCHITECTURE 10). */
@Slf4j
@Service
public class AdjustmentService {

    private final AdjustmentRepository adjustments;
    private final AccountRepository accounts;
    private final JournalService journal;
    private final AuditService audit;
    private final ObjectMapper mapper;

    public AdjustmentService(AdjustmentRepository adjustments, AccountRepository accounts, JournalService journal,
                             AuditService audit, ObjectMapper mapper) {
        this.adjustments = adjustments;
        this.accounts = accounts;
        this.journal = journal;
        this.audit = audit;
        this.mapper = mapper;
    }

    @Transactional
    public AdjustmentResponse request(AdjustmentRequest req, Authentication caller) {
        try {
            Currency.getInstance(req.currency());
        } catch (IllegalArgumentException e) {
            throw new PaymentsException(ErrorCode.VALIDATION_FAILED, "Unknown ISO 4217 currency");
        }
        if (req.debitAccount().equals(req.creditAccount())) {
            throw new PaymentsException(ErrorCode.VALIDATION_FAILED, "Debit and credit accounts must differ");
        }
        for (String id : List.of(req.debitAccount(), req.creditAccount())) {
            var acc = accounts.find(id).orElseThrow(
                    () -> new PaymentsException(ErrorCode.NOT_FOUND, "Account not found: " + id));
            if (!acc.currency().equals(req.currency())) {
                throw new PaymentsException(ErrorCode.VALIDATION_FAILED, "Currency mismatch on " + id);
            }
        }
        UUID id = Ids.newId();
        adjustments.insert(id, req.debitAccount(), req.creditAccount(), req.amountMinor(), req.currency(),
                req.reason(), caller.getName());
        log.info("Adjustment {} requested by {}", id, caller.getName());
        AdjustmentResponse requested = adjustments.find(id).orElseThrow();
        audit.record(caller.getName(), "ADJUSTMENT_REQUESTED", "ADJUSTMENT", id.toString(), null,
                mapper.valueToTree(requested));
        return requested;
    }

    @Transactional
    public AdjustmentResponse approve(UUID id, Authentication caller) {
        AdjustmentResponse adj = pendingForDecision(id, caller);
        UUID entryId = journal.post(id, null, JournalKind.ADJUSTMENT, null, "ADJUSTMENT: " + adj.reason(),
                adj.requestedBy() + "+" + caller.getName(),
                List.of(PostingLine.debit(adj.debitAccount(), adj.amountMinor(), adj.currency()),
                        PostingLine.credit(adj.creditAccount(), adj.amountMinor(), adj.currency())),
                Map.of());
        adjustments.decide(id, "APPLIED", caller.getName(), entryId);
        log.info("Adjustment {} approved by {} as entry {}", id, caller.getName(), entryId);
        AdjustmentResponse applied = adjustments.find(id).orElseThrow();
        audit.record(caller.getName(), "ADJUSTMENT_APPROVED", "ADJUSTMENT", id.toString(),
                mapper.valueToTree(adj), mapper.valueToTree(applied));
        return applied;
    }

    @Transactional
    public AdjustmentResponse reject(UUID id, Authentication caller) {
        AdjustmentResponse pending = pendingForDecision(id, caller);
        adjustments.decide(id, "REJECTED", caller.getName(), null);
        log.info("Adjustment {} rejected by {}", id, caller.getName());
        AdjustmentResponse rejected = adjustments.find(id).orElseThrow();
        audit.record(caller.getName(), "ADJUSTMENT_REJECTED", "ADJUSTMENT", id.toString(),
                mapper.valueToTree(pending), mapper.valueToTree(rejected));
        return rejected;
    }

    @Transactional(readOnly = true)
    public AdjustmentResponse get(UUID id) {
        return adjustments.find(id).orElseThrow(
                () -> new PaymentsException(ErrorCode.NOT_FOUND, "Adjustment not found"));
    }

    /** Maker != checker is enforced on the token subject, in the service layer. */
    private AdjustmentResponse pendingForDecision(UUID id, Authentication caller) {
        AdjustmentResponse adj = adjustments.findForUpdate(id).orElseThrow(
                () -> new PaymentsException(ErrorCode.NOT_FOUND, "Adjustment not found"));
        if (adj.requestedBy().equals(caller.getName())) {
            throw new PaymentsException(ErrorCode.MAKER_CHECKER_VIOLATION,
                    "An adjustment must be decided by a different OPS user than the requester");
        }
        if (!"PENDING".equals(adj.status())) {
            throw new PaymentsException(ErrorCode.INVALID_STATE, "Adjustment is already " + adj.status());
        }
        return adj;
    }
}
