package com.guardianservices.payments.fraud.screening;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.guardianservices.payments.common.events.EventEnvelope;
import com.guardianservices.payments.common.events.Topics;
import com.guardianservices.payments.common.ids.Ids;
import com.guardianservices.payments.common.outbox.OutboxWriter;
import com.guardianservices.payments.fraud.holdqueue.HoldRepository;
import com.guardianservices.payments.fraud.rules.BeneficiaryRepository;
import com.guardianservices.payments.fraud.rules.CumulativeAmounts;
import com.guardianservices.payments.fraud.rules.Hit;
import com.guardianservices.payments.fraud.rules.RuleEngine;
import com.guardianservices.payments.fraud.rules.Screening;
import com.guardianservices.payments.fraud.rules.ScreeningContext;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.UUID;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Handles one {@code ScreenTransfer} command in one DB transaction: de-duplicate, run the rules, persist the decision
 * (and a hold when held), store the reply and write it to the outbox.
 */
@Slf4j
@Service
public class FraudScreeningService {

    static final String PRODUCER = "fraud-screening";
    private static final Pattern ACCOUNT = Pattern.compile("^ACC-\\d{4,12}$");

    private final RuleEngine engine;
    private final CumulativeAmounts amounts;
    private final DecisionRepository decisions;
    private final HoldRepository holds;
    private final BeneficiaryRepository beneficiaries;
    private final OutboxWriter outbox;
    private final JdbcClient jdbc;
    private final ObjectMapper mapper;
    private final MeterRegistry meters;

    public FraudScreeningService(RuleEngine engine, CumulativeAmounts amounts, DecisionRepository decisions,
                                 HoldRepository holds, BeneficiaryRepository beneficiaries, OutboxWriter outbox,
                                 JdbcClient jdbc, ObjectMapper mapper, MeterRegistry meters) {
        this.engine = engine;
        this.amounts = amounts;
        this.decisions = decisions;
        this.holds = holds;
        this.beneficiaries = beneficiaries;
        this.outbox = outbox;
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.meters = meters;
    }

    @Transactional
    public void handle(EventEnvelope cmd) {
        if (!"ScreenTransfer".equals(cmd.type())) {
            throw new IllegalArgumentException("Unknown fraud command: " + cmd.type());
        }
        if (cmd.eventId() == null || cmd.transferId() == null) {
            throw new IllegalArgumentException("Command needs eventId and transferId");
        }
        ScreeningContext ctx = context(cmd);
        int claimed = jdbc.sql("INSERT INTO processed_commands (command_id, processed_at) VALUES (:c, now()) "
                + "ON CONFLICT DO NOTHING").param("c", cmd.eventId()).update();
        if (claimed == 0) {
            replayStoredReply(cmd);
            return;
        }

        amounts.record(ctx.debtorAccount(), ctx.transferId(), ctx.amountMinor(), ctx.now());   // idempotent per transfer
        Screening screening = engine.evaluate(ctx);
        UUID decisionId = Ids.newId();
        decisions.insert(decisionId, ctx.transferId(), screening.verdict().name(), screening.hits());
        recordMetrics(screening);

        ObjectNode payload = mapper.createObjectNode().put("commandId", cmd.eventId().toString())
                .put("decision", screening.verdict().name());
        ArrayNode reasons = payload.putArray("reasons");
        screening.hits().forEach(h -> reasons.add(h.type()));
        String type;
        switch (screening.verdict()) {
            case APPROVED -> {
                type = "ScreeningApproved";
                beneficiaries.record(ctx.debtorAccount(), ctx.creditorAccount(), ctx.transferId());
            }
            case HELD -> {
                type = "ScreeningHeld";
                holds.insert(Ids.newId(), cmd, ctx, decisionId, screening.decidingHit().type());
                holdEvent("HoldOpened", ctx.transferId(), screening.decidingHit().type(), null, cmd);
            }
            default -> {
                type = "ScreeningRejected";
                payload.put("reason", screening.decidingHit().type());
            }
        }
        EventEnvelope reply = EventEnvelope.of(type, PRODUCER, cmd.correlationId(), cmd.eventId().toString(),
                cmd.sagaId(), cmd.transferId(), payload);
        storeReply(cmd.eventId(), reply);
        outbox.write(Topics.SAGA_REPLIES, cmd.transferId(), reply);
        log.info("Transfer {} screened: {} {}", ctx.transferId(), screening.verdict(),
                screening.hits().stream().map(Hit::type).toList());
    }

    private ScreeningContext context(EventEnvelope cmd) {
        JsonNode p = cmd.payload();
        if (p == null) {
            throw new IllegalArgumentException("ScreenTransfer has no payload");
        }
        for (String f : new String[] {"debtorAccount", "creditorAccount"}) {
            if (!p.hasNonNull(f) || !ACCOUNT.matcher(p.get(f).asText()).matches()) {
                throw new IllegalArgumentException("ScreenTransfer has an invalid " + f);
            }
        }
        if (!p.hasNonNull("amountMinor") || !p.get("amountMinor").isIntegralNumber() || p.get("amountMinor").asLong() <= 0) {
            throw new IllegalArgumentException("ScreenTransfer has an invalid amountMinor");
        }
        if (!p.hasNonNull("currency") || p.get("currency").asText().length() != 3) {
            throw new IllegalArgumentException("ScreenTransfer has an invalid currency");
        }
        try {
            UUID.fromString(cmd.transferId());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("transferId is not a UUID", e);
        }
        return new ScreeningContext(cmd.transferId(), p.get("debtorAccount").asText(),
                p.get("creditorAccount").asText(), p.hasNonNull("creditorName") ? p.get("creditorName").asText() : null,
                p.get("amountMinor").asLong(), p.get("currency").asText(),
                p.hasNonNull("makerUserId") ? p.get("makerUserId").asText() : null, Instant.now());
    }

    /** One count per decision, tagged with the rule that decided it ("none" when approved), so the series sum up. */
    private void recordMetrics(Screening s) {
        Hit deciding = s.decidingHit();
        String rule = deciding == null ? "none" : deciding.type();
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                meters.counter("fraud.decisions", "decision", s.verdict().name(), "rule", rule).increment();
            }
        });
    }

    void holdEvent(String type, String transferId, String reason, String by, EventEnvelope cmd) {
        ObjectNode p = mapper.createObjectNode().put("transferId", transferId).put("reason", reason);
        if (by != null) {
            p.put("by", by);
        }
        outbox.write(Topics.FRAUD_HOLD_QUEUE, transferId, EventEnvelope.of(type, PRODUCER, cmd.correlationId(), null,
                cmd.sagaId(), transferId, p));
    }

    private void replayStoredReply(EventEnvelope cmd) {
        String stored = jdbc.sql("SELECT reply::text FROM processed_commands WHERE command_id = :c")
                .param("c", cmd.eventId()).query(String.class).optional().orElse(null);
        if (stored == null) {
            throw new IllegalStateException("Command " + cmd.eventId() + " is being processed concurrently");
        }
        try {
            EventEnvelope original = mapper.readValue(stored, EventEnvelope.class);
            outbox.write(Topics.SAGA_REPLIES, cmd.transferId(), new EventEnvelope(Ids.newId(), original.type(),
                    original.version(), Instant.now(), original.correlationId(), original.causationId(),
                    original.sagaId(), original.transferId(), original.producer(), original.payload()));
            log.info("Duplicate command {}: stored reply re-sent", cmd.eventId());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Corrupt stored reply", e);
        }
    }

    private void storeReply(UUID commandId, EventEnvelope reply) {
        try {
            jdbc.sql("UPDATE processed_commands SET reply = CAST(:r AS jsonb) WHERE command_id = :c")
                    .param("r", mapper.writeValueAsString(reply)).param("c", commandId).update();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialise reply", e);
        }
    }
}
