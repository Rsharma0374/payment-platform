package com.guardianservices.payments.orchestrator.saga;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.guardianservices.payments.common.events.EventEnvelope;
import com.guardianservices.payments.common.events.Topics;
import com.guardianservices.payments.common.ids.Ids;
import com.guardianservices.payments.common.outbox.OutboxWriter;
import com.guardianservices.payments.common.outbox.ProcessedMessages;
import com.guardianservices.payments.orchestrator.commands.CommandFactory;
import com.guardianservices.payments.orchestrator.config.OrchestratorProperties;
import com.guardianservices.payments.orchestrator.saga.SagaTransitions.Transition;
import com.guardianservices.payments.orchestrator.saga.repository.SagaRepository;
import java.time.Instant;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Executes the saga: starts it from {@code TransferAccepted}, advances it on replies and recovers it after a crash.
 * Every state change and the outbox rows it produces (next command, status events) commit in one transaction.
 */
@Slf4j
@Service
public class SagaService {

    private final SagaRepository sagas;
    private final CommandFactory commands;
    private final OutboxWriter outbox;
    private final ProcessedMessages processed;
    private final ObjectMapper mapper;
    private final SagaMetrics metrics;
    private final SagaTracing tracing;
    private final OrchestratorProperties props;

    public SagaService(SagaRepository sagas, CommandFactory commands, OutboxWriter outbox,
                       ProcessedMessages processed, ObjectMapper mapper, SagaMetrics metrics, SagaTracing tracing,
                       OrchestratorProperties props) {
        this.sagas = sagas;
        this.commands = commands;
        this.outbox = outbox;
        this.processed = processed;
        this.mapper = mapper;
        this.metrics = metrics;
        this.tracing = tracing;
        this.props = props;
    }

    // ------------------------------------------------------------------------------------------ start

    /** Starts a saga for an accepted transfer (idempotent on event id and on transfer id). */
    @Transactional
    public void start(EventEnvelope accepted) {
        if (!"TransferAccepted".equals(accepted.type())) {
            return;
        }
        JsonNode p = accepted.payload();
        if (accepted.eventId() == null || p == null || accepted.transferId() == null) {
            throw new IllegalArgumentException("Malformed TransferAccepted event");
        }
        ObjectNode context = context(accepted);
        if (!processed.firstTime(ProcessedMessages.Table.EVENTS, accepted.eventId())) {
            log.info("Duplicate TransferAccepted {} ignored", accepted.eventId());
            return;
        }
        SagaRow saga = new SagaRow(Ids.newId(), UUID.fromString(accepted.transferId()), SagaStep.HOLD_FUNDS,
                SagaStatus.RUNNING, null, null, 0, accepted.correlationId(), null, context);
        if (!sagas.insert(saga)) {
            log.warn("A saga already exists for transfer {}; duplicate TransferAccepted ignored", saga.transferId());
            return;
        }
        issue(saga, SagaStep.HOLD_FUNDS, 0, accepted.eventId().toString());
        log.info("Saga {} started for transfer {}", saga.sagaId(), saga.transferId());
    }

    private ObjectNode context(EventEnvelope accepted) {
        JsonNode p = accepted.payload();
        for (String field : new String[] {"debtorAccount", "creditorAccount", "currency", "makerUserId"}) {
            if (!p.hasNonNull(field) || p.get(field).asText().isBlank()) {
                throw new IllegalArgumentException("TransferAccepted is missing " + field);
            }
        }
        if (!p.hasNonNull("amountMinor") || !p.get("amountMinor").isIntegralNumber() || p.get("amountMinor").asLong() <= 0) {
            throw new IllegalArgumentException("TransferAccepted has an invalid amountMinor");
        }
        ObjectNode ctx = mapper.createObjectNode();
        ctx.put("debtorAccount", p.get("debtorAccount").asText());
        ctx.put("creditorAccount", p.get("creditorAccount").asText());
        ctx.put("amountMinor", p.get("amountMinor").asLong());
        ctx.put("currency", p.get("currency").asText());
        ctx.put("makerUserId", p.get("makerUserId").asText());
        ctx.put("ownerCheck", p.path("ownerCheck").asText("ENFORCE"));
        if (p.hasNonNull("endToEndId")) {
            ctx.put("endToEndId", p.get("endToEndId").asText());
        }
        return ctx;
    }

    // ------------------------------------------------------------------------------------------ replies

    /** Advances the saga on a reply from the ledger or fraud service. */
    @Transactional
    public void onReply(EventEnvelope reply) {
        if (reply.eventId() == null || reply.type() == null || reply.transferId() == null || reply.payload() == null
                || !reply.payload().hasNonNull("commandId")) {
            throw new IllegalArgumentException("Malformed saga reply");
        }
        UUID commandId = UUID.fromString(reply.payload().get("commandId").asText());
        UUID transferId = UUID.fromString(reply.transferId());
        if (!processed.firstTime(ProcessedMessages.Table.REPLIES, reply.eventId())) {
            log.info("Duplicate reply {} ignored", reply.eventId());
            return;
        }
        SagaRow saga = sagas.findByTransferForUpdate(transferId).orElse(null);
        if (saga == null) {
            log.warn("Reply {} for transfer {} with no saga ignored", reply.type(), transferId);
            return;
        }
        if (saga.status().isTerminal()) {
            log.info("Reply {} for finished saga {} ({}) ignored", reply.type(), saga.sagaId(), saga.status());
            return;
        }
        if (!commandId.equals(saga.lastCommandId())) {
            log.info("Stale reply {} (command {}, awaiting {}) ignored", reply.type(), commandId, saga.lastCommandId());
            return;
        }
        String reason = reply.payload().hasNonNull("reason") ? reply.payload().get("reason").asText() : null;
        Transition t = SagaTransitions.decide(saga.step(), saga.status(), reply.type(), reason, saga.attempts(),
                props.maxCommandAttempts());
        apply(saga, t, reply);
    }

    private void apply(SagaRow saga, Transition t, EventEnvelope reply) {
        String replyId = reply.eventId().toString();
        UUID waitingOn = saga.lastCommandId();
        switch (t.outcome()) {
            case IGNORE -> log.warn("Reply {} is not expected at step {} / {}; ignored", reply.type(), saga.step(),
                    saga.status());
            case ADVANCE -> {
                finish(saga, waitingOn, "COMPLETED");
                t.reports().forEach(s -> report(saga, s, null));
                issue(saga, t.next(), 0, replyId);
            }
            case PAUSE -> {
                finish(saga, waitingOn, "HELD");
                sagas.transition(saga.sagaId(), saga.step(), SagaStatus.PAUSED, null);
                t.reports().forEach(s -> report(saga, s, null));
                log.info("Saga {} paused at {}: transfer held for review", saga.sagaId(), saga.step());
            }
            case RETRY -> {
                finish(saga, waitingOn, "RETRIED");
                log.info("Saga {} retrying {} after transient failure (attempt {})", saga.sagaId(), saga.step(),
                        saga.attempts() + 1);
                issue(saga, saga.step(), saga.attempts() + 1, replyId);
            }
            case COMPENSATE -> {
                finish(saga, waitingOn, "FAILED");
                sagas.setFailureReason(saga.sagaId(), t.reason());
                log.info("Saga {} failed at {} ({}); compensating with {}", saga.sagaId(), saga.step(), t.reason(),
                        t.next());
                issue(withReason(saga, t.reason()), t.next(), 0, replyId);
            }
            case FAIL -> {
                finish(saga, waitingOn, saga.step().isCompensation() ? "COMPLETED" : "FAILED");
                String reason = t.reason() != null ? t.reason() : saga.failureReason();
                end(saga, SagaStatus.FAILED, reason, t.reports());
            }
            case COMPENSATION_FAILED -> {
                finish(saga, waitingOn, "FAILED");
                end(saga, SagaStatus.COMPENSATION_FAILED, saga.failureReason() == null ? t.reason()
                        : saga.failureReason() + "; " + t.reason(), t.reports());
                log.error("Saga {} could not compensate ({}): operator attention needed", saga.sagaId(), t.reason());
            }
            case COMPLETE -> {
                finish(saga, waitingOn, "COMPLETED");
                t.reports().forEach(s -> report(saga, s, null));
                end(saga, SagaStatus.COMPLETED, null, java.util.List.of());
            }
            default -> throw new IllegalStateException("Unhandled outcome " + t.outcome());
        }
    }

    // ------------------------------------------------------------------------------------------ recovery

    /**
     * Re-publishes the last command of every saga that has waited for a reply longer than the command timeout.
     * The envelope (and so the commandId) is unchanged: the receivers are idempotent on it.
     */
    @Transactional
    public int resendStuck() {
        Instant cutoff = Instant.now().minus(props.commandTimeout());
        var stuck = sagas.lockStuck(cutoff, 100);
        for (SagaRow saga : stuck) {
            String json = sagas.commandJson(saga.lastCommandId()).orElseThrow(
                    () -> new IllegalStateException("No stored command " + saga.lastCommandId()));
            try {
                EventEnvelope command = mapper.readValue(json, EventEnvelope.class);
                outbox.write(saga.step().topic(), saga.transferId().toString(), command, Ids.newId());
            } catch (JsonProcessingException e) {
                throw new IllegalStateException("Corrupt stored command " + saga.lastCommandId(), e);
            }
            sagas.touchCommand(saga.sagaId());
            metrics.commandResent();
            log.warn("Saga {} had no reply to {} for {}; command {} re-issued", saga.sagaId(), saga.step(),
                    props.commandTimeout(), saga.lastCommandId());
        }
        return stuck.size();
    }

    // ------------------------------------------------------------------------------------------ helpers

    /** Issues the command for {@code step} and records the saga as waiting for its reply. */
    private void issue(SagaRow saga, SagaStep step, int attempts, String causationId) {
        EventEnvelope command = commands.build(saga, step, causationId);
        SagaStatus status = step.isCompensation() ? SagaStatus.COMPENSATING : SagaStatus.RUNNING;
        try {
            sagas.insertStep(saga.sagaId(), step, command.eventId(), mapper.writeValueAsString(command));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialise command", e);
        }
        sagas.recordCommand(saga.sagaId(), step, status, command.eventId(), attempts);
        outbox.write(step.topic(), saga.transferId().toString(), command);
    }

    private void finish(SagaRow saga, UUID commandId, String outcome) {
        // a step parked for a human decision was already timed when it was parked; don't count the wait twice
        sagas.finishStep(commandId, outcome).filter(f -> !f.wasHeld()).ifPresent(f -> {
            metrics.stepFinished(saga.step(), f.took());
            tracing.stepFinished(saga.step(), saga.sagaId(), saga.transferId(), f.startedAt(), outcome);
        });
    }

    private void end(SagaRow saga, SagaStatus status, String reason, java.util.List<String> reports) {
        sagas.transition(saga.sagaId(), saga.step(), status, reason);
        for (String s : reports) {
            report(saga, s, reason);
        }
        ObjectNode payload = mapper.createObjectNode().put("sagaId", saga.sagaId().toString());
        if (reason != null) {
            payload.put("reason", reason);
        }
        if (status == SagaStatus.COMPENSATION_FAILED) {
            payload.put("compensationFailed", true);
        }
        String type = status == SagaStatus.COMPLETED ? "TransferCompleted" : "TransferFailed";
        outbox.write(Topics.TRANSFER_EVENTS, saga.transferId().toString(), EventEnvelope.of(type,
                CommandFactory.PRODUCER, saga.correlationId(), null, saga.sagaId().toString(),
                saga.transferId().toString(), payload));
        metrics.sagaEnded(status);
        log.info("Saga {} ended {}{}", saga.sagaId(), status, reason == null ? "" : " (" + reason + ")");
    }

    /** TransferStatusChanged: payment-api applies it to transfer.status. */
    private void report(SagaRow saga, String status, String reason) {
        ObjectNode payload = mapper.createObjectNode().put("status", status);
        if (reason != null && "FAILED".equals(status)) {
            payload.put("reason", reason);
        }
        outbox.write(Topics.TRANSFER_STATUS, saga.transferId().toString(), EventEnvelope.of("TransferStatusChanged",
                CommandFactory.PRODUCER, saga.correlationId(), null, saga.sagaId().toString(),
                saga.transferId().toString(), payload));
    }

    private static SagaRow withReason(SagaRow s, String reason) {
        return new SagaRow(s.sagaId(), s.transferId(), s.step(), s.status(), s.lastCommandId(), s.lastCommandSentAt(),
                s.attempts(), s.correlationId(), reason, s.context());
    }
}
