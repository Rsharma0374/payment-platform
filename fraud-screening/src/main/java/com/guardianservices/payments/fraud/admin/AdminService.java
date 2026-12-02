package com.guardianservices.payments.fraud.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.guardianservices.payments.common.audit.AuditService;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.guardianservices.payments.common.errors.ErrorCode;
import com.guardianservices.payments.common.errors.PaymentsException;
import com.guardianservices.payments.common.events.EventEnvelope;
import com.guardianservices.payments.common.events.Topics;
import com.guardianservices.payments.common.ids.Ids;
import com.guardianservices.payments.common.outbox.OutboxWriter;
import com.guardianservices.payments.fraud.admin.dto.ChangeResponse;
import com.guardianservices.payments.fraud.admin.dto.RuleChangeRequest;
import com.guardianservices.payments.fraud.admin.dto.SanctionChangeRequest;
import com.guardianservices.payments.fraud.rules.Action;
import com.guardianservices.payments.fraud.rules.RuleDef;
import com.guardianservices.payments.fraud.rules.RuleRepository;
import com.guardianservices.payments.fraud.rules.SanctionsRepository;
import java.util.List;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Four-eyes administration of fraud rules and the sanctions list (SECURITY A3/A5). One ADMIN proposes; a different
 * ADMIN applies or rejects. Every change keeps its before/after values and is published to {@code payments.audit}.
 */
@Slf4j
@Service
public class AdminService {

    private static final String PRODUCER = "fraud-screening";

    private final AdminChangeRepository changes;
    private final RuleRepository rules;
    private final SanctionsRepository sanctions;
    private final OutboxWriter outbox;
    private final ObjectMapper mapper;
    private final AuditService chain;

    public AdminService(AdminChangeRepository changes, RuleRepository rules, SanctionsRepository sanctions,
                        OutboxWriter outbox, ObjectMapper mapper, AuditService chain) {
        this.changes = changes;
        this.rules = rules;
        this.sanctions = sanctions;
        this.outbox = outbox;
        this.mapper = mapper;
        this.chain = chain;
    }

    // ------------------------------------------------------------------------------------ reads

    @Transactional(readOnly = true)
    public List<JsonNode> listRules() {
        return rules.findAllOrdered().stream().map(this::ruleJson).map(n -> (JsonNode) n).toList();
    }

    @Transactional(readOnly = true)
    public List<SanctionsRepository.Entry> listSanctions() {
        return sanctions.findAll();
    }

    @Transactional(readOnly = true)
    public List<ChangeResponse> listChanges(String status) {
        if (status != null && !status.isBlank() && !List.of("PENDING", "APPLIED", "REJECTED").contains(status)) {
            throw new PaymentsException(ErrorCode.VALIDATION_FAILED, "Unknown status filter");
        }
        return changes.list(status == null || status.isBlank() ? null : status, 200);
    }

    // ------------------------------------------------------------------------------------ propose

    @Transactional
    public ChangeResponse requestRuleChange(RuleChangeRequest req, Authentication caller) {
        RuleDef current = rules.findByType(req.ruleType())
                .orElseThrow(() -> new PaymentsException(ErrorCode.NOT_FOUND, "Unknown rule type"));
        if (req.params() == null && req.action() == null && req.enabled() == null && req.priority() == null) {
            throw new PaymentsException(ErrorCode.VALIDATION_FAILED, "Nothing to change");
        }
        JsonNode params = req.params() != null ? req.params() : current.params();
        RuleParams.validate(req.ruleType(), params);
        ObjectNode after = mapper.createObjectNode();
        after.put("type", req.ruleType());
        after.set("params", params);
        after.put("action", req.action() != null ? req.action() : current.action().name());
        after.put("enabled", req.enabled() != null ? req.enabled() : current.enabled());
        after.put("priority", req.priority() != null ? req.priority() : current.priority());
        UUID id = Ids.newId();
        changes.insert(id, "RULE", "UPDATE", req.ruleType(), after, ruleJson(current), after, current.version(),
                req.reason(), caller.getName());
        chain.record(caller.getName(), "ADMIN_CHANGE_PROPOSED", "RULE", id.toString(), ruleJson(current), after);
        log.info("Rule change {} for {} proposed by {}", id, req.ruleType(), caller.getName());
        return changes.find(id).orElseThrow().change();
    }

    @Transactional
    public ChangeResponse requestSanctionChange(SanctionChangeRequest req, Authentication caller) {
        UUID id = Ids.newId();
        ObjectNode proposed = mapper.createObjectNode().put("operation", req.operation().name());
        if (req.operation() == SanctionChangeRequest.Operation.ADD) {
            boolean hasName = req.name() != null && !req.name().isBlank();
            boolean hasAccount = req.accountRef() != null && !req.accountRef().isBlank();
            if (!hasName && !hasAccount) {
                throw new PaymentsException(ErrorCode.VALIDATION_FAILED, "ADD needs a name and/or an accountRef");
            }
            proposed.put("name", req.name()).put("accountRef", req.accountRef());
            changes.insert(id, "SANCTION", "ADD", hasAccount ? req.accountRef() : req.name(), proposed, null, proposed,
                    null, req.reason(), caller.getName());
        } else {
            if (req.id() == null) {
                throw new PaymentsException(ErrorCode.VALIDATION_FAILED, "REMOVE needs an id");
            }
            SanctionsRepository.Entry e = sanctions.findById(req.id())
                    .orElseThrow(() -> new PaymentsException(ErrorCode.NOT_FOUND, "Sanctions entry not found"));
            if (!e.active()) {
                throw new PaymentsException(ErrorCode.INVALID_STATE, "Sanctions entry is already inactive");
            }
            proposed.put("id", e.id());
            changes.insert(id, "SANCTION", "REMOVE", String.valueOf(e.id()), proposed, entryJson(e), null, null,
                    req.reason(), caller.getName());
        }
        chain.record(caller.getName(), "ADMIN_CHANGE_PROPOSED", "SANCTION", id.toString(), null, proposed);
        log.info("Sanctions change {} proposed by {}", id, caller.getName());
        return changes.find(id).orElseThrow().change();
    }

    // ------------------------------------------------------------------------------------ decide

    @Transactional
    public ChangeResponse approve(UUID changeId, Authentication caller) {
        AdminChangeRepository.Row row = lockPending(changeId, caller);
        ChangeResponse c = row.change();
        JsonNode after;
        if ("RULE".equals(c.target())) {
            RuleDef current = rules.findByTypeForUpdate(c.subject())
                    .orElseThrow(() -> new PaymentsException(ErrorCode.NOT_FOUND, "Unknown rule type"));
            if (row.baseVersion() == null || current.version() != row.baseVersion()) {
                throw new PaymentsException(ErrorCode.CONFLICT,
                        "The rule changed since this request was made; propose it again");
            }
            JsonNode p = c.proposed();
            RuleParams.validate(c.subject(), p.get("params"));
            rules.update(c.subject(), p.get("params").toString(), Action.valueOf(p.get("action").asText()),
                    p.get("enabled").asBoolean(), p.get("priority").asInt(),
                    c.requestedBy() + "+" + caller.getName());
            after = ruleJson(rules.findByType(c.subject()).orElseThrow());
        } else if ("ADD".equals(c.operation())) {
            long id = sanctions.insert(textOrNull(c.proposed(), "name"), textOrNull(c.proposed(), "accountRef"),
                    c.requestedBy() + "+" + caller.getName());
            after = sanctions.findById(id).map(this::entryJson).orElseThrow();
        } else {
            long id = c.proposed().get("id").asLong();
            if (!sanctions.deactivate(id)) {
                throw new PaymentsException(ErrorCode.INVALID_STATE, "Sanctions entry is already inactive");
            }
            after = sanctions.findById(id).map(this::entryJson).orElseThrow();
        }
        changes.decide(changeId, "APPLIED", caller.getName(), after);
        audit("AdminChangeApplied", c, caller.getName(), after);
        log.info("Admin change {} ({} {}) applied by {}", changeId, c.target(), c.subject(), caller.getName());
        return changes.find(changeId).orElseThrow().change();
    }

    @Transactional
    public ChangeResponse reject(UUID changeId, Authentication caller) {
        ChangeResponse c = lockPending(changeId, caller).change();
        changes.decide(changeId, "REJECTED", caller.getName(), null);
        audit("AdminChangeRejected", c, caller.getName(), null);
        log.info("Admin change {} rejected by {}", changeId, caller.getName());
        return changes.find(changeId).orElseThrow().change();
    }

    private AdminChangeRepository.Row lockPending(UUID changeId, Authentication caller) {
        AdminChangeRepository.Row row = changes.findForUpdate(changeId)
                .orElseThrow(() -> new PaymentsException(ErrorCode.NOT_FOUND, "Change not found"));
        if (row.change().requestedBy().equals(caller.getName())) {
            throw new PaymentsException(ErrorCode.MAKER_CHECKER_VIOLATION,
                    "A change must be decided by a different ADMIN than the one who proposed it");
        }
        if (!"PENDING".equals(row.change().status())) {
            throw new PaymentsException(ErrorCode.INVALID_STATE, "Change is already " + row.change().status());
        }
        return row;
    }

    // ------------------------------------------------------------------------------------ helpers

    private void audit(String type, ChangeResponse c, String decidedBy, JsonNode after) {
        ObjectNode p = mapper.createObjectNode().put("changeId", c.changeId()).put("target", c.target())
                .put("operation", c.operation()).put("subject", c.subject()).put("requestedBy", c.requestedBy())
                .put("decidedBy", decidedBy).put("reason", c.reason());
        p.set("before", c.before());
        p.set("after", after);
        outbox.write(Topics.AUDIT, c.changeId(), EventEnvelope.of(type, PRODUCER, null, null, null, null, p));
        // the tamper-evident record keeps the before/after of the configuration change (SECURITY A5, A7)
        chain.record(decidedBy, "AdminChangeApplied".equals(type) ? "ADMIN_CHANGE_APPLIED" : "ADMIN_CHANGE_REJECTED",
                c.target(), c.changeId(), c.before(), after);
    }

    private ObjectNode ruleJson(RuleDef r) {
        ObjectNode n = mapper.createObjectNode();
        n.put("type", r.type());
        n.set("params", r.params());
        n.put("action", r.action().name());
        n.put("enabled", r.enabled());
        n.put("priority", r.priority());
        n.put("version", r.version());
        return n;
    }

    private ObjectNode entryJson(SanctionsRepository.Entry e) {
        return mapper.createObjectNode().put("id", e.id()).put("name", e.name()).put("accountRef", e.accountRef())
                .put("active", e.active());
    }

    private static String textOrNull(JsonNode n, String field) {
        return n.hasNonNull(field) && !n.get(field).asText().isBlank() ? n.get(field).asText() : null;
    }
}
