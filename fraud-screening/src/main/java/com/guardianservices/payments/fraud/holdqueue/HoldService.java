package com.guardianservices.payments.fraud.holdqueue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.guardianservices.payments.common.audit.AuditService;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.guardianservices.payments.common.errors.ErrorCode;
import com.guardianservices.payments.common.errors.PaymentsException;
import com.guardianservices.payments.common.events.EventEnvelope;
import com.guardianservices.payments.common.events.Topics;
import com.guardianservices.payments.common.ids.Ids;
import com.guardianservices.payments.common.outbox.OutboxWriter;
import com.guardianservices.payments.fraud.holdqueue.dto.HoldResponse;
import com.guardianservices.payments.fraud.rules.BeneficiaryRepository;
import com.guardianservices.payments.fraud.screening.DecisionRepository;
import com.guardianservices.payments.fraud.rules.Action;
import com.guardianservices.payments.fraud.rules.Hit;
import java.util.List;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Hold-queue decisions. A release re-emits {@code ScreeningApproved} with the ORIGINAL ScreenTransfer commandId (so the
 * orchestrator matches it and resumes at CAPTURE) plus {@code releasedBy}; a reject emits {@code ScreeningRejected}.
 * The releaser must differ from the maker (SECURITY A3), checked on the token subject.
 */
@Slf4j
@Service
public class HoldService {

    private static final String PRODUCER = "fraud-screening";
    private static final int MAX_PAGE = 200;

    private final HoldRepository holds;
    private final DecisionRepository decisions;
    private final BeneficiaryRepository beneficiaries;
    private final OutboxWriter outbox;
    private final ObjectMapper mapper;
    private final AuditService audit;

    public HoldService(HoldRepository holds, DecisionRepository decisions, BeneficiaryRepository beneficiaries,
                       OutboxWriter outbox, ObjectMapper mapper, AuditService audit) {
        this.holds = holds;
        this.decisions = decisions;
        this.beneficiaries = beneficiaries;
        this.outbox = outbox;
        this.mapper = mapper;
        this.audit = audit;
    }

    @Transactional(readOnly = true)
    public List<HoldResponse> list(String status, int page, int size) {
        if (status != null && !status.isBlank() && !List.of("OPEN", "RELEASED", "REJECTED").contains(status)) {
            throw new PaymentsException(ErrorCode.VALIDATION_FAILED, "Unknown status filter");
        }
        int capped = Math.max(1, Math.min(size, MAX_PAGE));
        return holds.list(status == null || status.isBlank() ? null : status, capped, Math.max(0, page) * capped)
                .stream().map(HoldResponse::of).toList();
    }

    @Transactional(readOnly = true)
    public HoldResponse get(UUID id) {
        return holds.find(id).map(HoldResponse::of)
                .orElseThrow(() -> new PaymentsException(ErrorCode.NOT_FOUND, "Hold not found"));
    }

    @Transactional
    public HoldResponse release(UUID id, String reason, Authentication caller) {
        HoldRow hold = lockOpen(id, caller);
        holds.resolve(id, "RELEASED", caller.getName(), reason == null ? "released" : reason);
        decisions.insert(Ids.newId(), hold.transferId(), "APPROVED",
                List.of(new Hit("MANUAL_RELEASE", Action.APPROVE, "released by " + caller.getName())));
        beneficiaries.record(hold.debtorAccount(), hold.creditorAccount(), hold.transferId());
        ObjectNode payload = payload(hold).put("decision", "APPROVED").put("releasedBy", caller.getName());
        outbox.write(Topics.SAGA_REPLIES, hold.transferId(), reply("ScreeningApproved", hold, payload));
        queueEvent("HoldReleased", hold, caller.getName());
        log.info("Hold {} for transfer {} released by {}", id, hold.transferId(), caller.getName());
        HoldResponse released = HoldResponse.of(holds.find(id).orElseThrow());
        audit.record(caller.getName(), "HOLD_RELEASED", "FRAUD_HOLD", id.toString(),
                mapper.valueToTree(HoldResponse.of(hold)), mapper.valueToTree(released));
        return released;
    }

    @Transactional
    public HoldResponse reject(UUID id, String reason, Authentication caller) {
        HoldRow hold = lockOpen(id, caller);
        holds.resolve(id, "REJECTED", caller.getName(), reason == null ? "rejected" : reason);
        decisions.insert(Ids.newId(), hold.transferId(), "REJECTED",
                List.of(new Hit("MANUAL_REJECT", Action.REJECT, "rejected by " + caller.getName())));
        ObjectNode payload = payload(hold).put("decision", "REJECTED").put("reason", "REJECTED_BY_CHECKER")
                .put("rejectedBy", caller.getName());
        outbox.write(Topics.SAGA_REPLIES, hold.transferId(), reply("ScreeningRejected", hold, payload));
        queueEvent("HoldRejected", hold, caller.getName());
        log.info("Hold {} for transfer {} rejected by {}", id, hold.transferId(), caller.getName());
        HoldResponse rejected = HoldResponse.of(holds.find(id).orElseThrow());
        audit.record(caller.getName(), "HOLD_REJECTED", "FRAUD_HOLD", id.toString(),
                mapper.valueToTree(HoldResponse.of(hold)), mapper.valueToTree(rejected));
        return rejected;
    }

    private HoldRow lockOpen(UUID id, Authentication caller) {
        HoldRow hold = holds.findForUpdate(id)
                .orElseThrow(() -> new PaymentsException(ErrorCode.NOT_FOUND, "Hold not found"));
        if (hold.makerUserId() != null && hold.makerUserId().equals(caller.getName())) {
            throw new PaymentsException(ErrorCode.MAKER_CHECKER_VIOLATION,
                    "A held transfer must be decided by someone other than its maker");
        }
        if (!"OPEN".equals(hold.status())) {
            throw new PaymentsException(ErrorCode.INVALID_STATE, "Hold is already " + hold.status());
        }
        return hold;
    }

    private ObjectNode payload(HoldRow hold) {
        return mapper.createObjectNode().put("commandId", hold.commandId().toString());
    }

    private EventEnvelope reply(String type, HoldRow hold, ObjectNode payload) {
        return EventEnvelope.of(type, PRODUCER, hold.correlationId(), hold.commandId().toString(), hold.sagaId(),
                hold.transferId(), payload);
    }

    private void queueEvent(String type, HoldRow hold, String by) {
        ObjectNode p = mapper.createObjectNode().put("transferId", hold.transferId()).put("by", by);
        outbox.write(Topics.FRAUD_HOLD_QUEUE, hold.transferId(), EventEnvelope.of(type, PRODUCER,
                hold.correlationId(), null, hold.sagaId(), hold.transferId(), p));
    }
}
