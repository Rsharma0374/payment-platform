package com.guardianservices.payments.orchestrator.commands;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.guardianservices.payments.common.events.EventEnvelope;
import com.guardianservices.payments.orchestrator.saga.SagaRow;
import com.guardianservices.payments.orchestrator.saga.SagaStep;
import org.springframework.stereotype.Component;

/**
 * Builds the command envelope for a saga step. Every command carries {@code commandId} (the envelope's event id),
 * {@code sagaId}, {@code transferId}, {@code correlationId} and {@code issuedAt} (ARCHITECTURE section 5.2).
 */
@Component
public class CommandFactory {

    public static final String PRODUCER = "orchestrator";

    private final ObjectMapper mapper;

    public CommandFactory(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    public EventEnvelope build(SagaRow saga, SagaStep step, String causationId) {
        if (step.commandType() == null) {
            throw new IllegalArgumentException("Step " + step + " issues no command");
        }
        return EventEnvelope.of(step.commandType(), PRODUCER, saga.correlationId(), causationId,
                saga.sagaId().toString(), saga.transferId().toString(), payload(saga.context(), step));
    }

    /** The payment's endToEndId, so the ledger can record it on the entry for reconciliation. */
    private static void endToEndId(ObjectNode p, JsonNode ctx) {
        if (ctx.hasNonNull("endToEndId")) {
            p.put("endToEndId", ctx.get("endToEndId").asText());
        }
    }

    private ObjectNode payload(JsonNode ctx, SagaStep step) {
        ObjectNode p = mapper.createObjectNode();
        switch (step) {
            case HOLD_FUNDS -> {
                p.put("accountId", ctx.get("debtorAccount").asText());
                p.put("amountMinor", ctx.get("amountMinor").asLong());
                p.put("currency", ctx.get("currency").asText());
                // ADR-0013: the ledger verifies the debtor account belongs to the maker unless OPS submitted it
                if ("ENFORCE".equals(ctx.path("ownerCheck").asText())) {
                    p.put("ownerRef", ctx.get("makerUserId").asText());
                }
            }
            case SCREEN -> {
                p.put("debtorAccount", ctx.get("debtorAccount").asText());
                p.put("creditorAccount", ctx.get("creditorAccount").asText());
                p.put("amountMinor", ctx.get("amountMinor").asLong());
                p.put("currency", ctx.get("currency").asText());
                p.put("makerUserId", ctx.get("makerUserId").asText());
            }
            case CREDIT -> {
                p.put("accountId", ctx.get("creditorAccount").asText());
                p.put("amountMinor", ctx.get("amountMinor").asLong());
                p.put("currency", ctx.get("currency").asText());
                endToEndId(p, ctx);
            }
            case CAPTURE, REVERSE_CAPTURE -> endToEndId(p, ctx);     // addressed by transferId; e2e lets the ledger tag the entry
            case RELEASE_HOLD -> {
                // addressed by the envelope's transferId alone; it posts no journal entry
            }
            default -> throw new IllegalArgumentException("Step " + step + " issues no command");
        }
        return p;
    }
}
