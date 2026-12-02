package com.guardianservices.payments.api.transfer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.guardianservices.payments.common.events.EventEnvelope;
import com.guardianservices.payments.common.events.Topics;
import com.guardianservices.payments.common.outbox.OutboxWriter;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;

/** Builds and writes {@code TransferAccepted} to the outbox (inside the caller's transaction). */
@Component
public class TransferEvents {

    private final OutboxWriter outbox;
    private final ObjectMapper mapper;

    public TransferEvents(OutboxWriter outbox, ObjectMapper mapper) {
        this.outbox = outbox;
        this.mapper = mapper;
    }

    /**
     * {@code ownerCheck} tells the ledger whether the debtor account must belong to {@code makerUserId}
     * (ENFORCE) or not (SKIP, OPS-initiated); payment-api cannot check this itself (ADR-0013).
     */
    public void transferAccepted(TransferRow t, String approvedBy) {
        ObjectNode payload = mapper.createObjectNode();
        payload.put("transferId", t.transferId().toString())
                .put("endToEndId", t.endToEndId())
                .put("debtorAccount", t.debtorAccount())
                .put("creditorAccount", t.creditorAccount())
                .put("amountMinor", t.amountMinor())
                .put("currency", t.currency())
                .put("makerUserId", t.makerUserId())
                .put("ownerCheck", t.ownerCheck());
        if (approvedBy != null) {
            payload.put("approvedBy", approvedBy);
        }
        String correlation = MDC.get("correlationId");
        outbox.write(Topics.TRANSFER_EVENTS, t.transferId().toString(), EventEnvelope.of("TransferAccepted",
                "payment-api", correlation != null ? correlation : t.correlationId(), null, null,
                t.transferId().toString(), payload));
    }

    public ObjectNode snapshot(TransferRow t) {
        ObjectNode n = mapper.createObjectNode();
        n.put("transferId", t.transferId().toString()).put("status", t.status().name())
                .put("endToEndId", t.endToEndId()).put("debtorAccount", t.debtorAccount())
                .put("creditorAccount", t.creditorAccount()).put("amountMinor", t.amountMinor())
                .put("currency", t.currency()).put("makerUserId", t.makerUserId());
        if (t.statusReason() != null) {
            n.put("statusReason", t.statusReason());
        }
        return n;
    }
}
