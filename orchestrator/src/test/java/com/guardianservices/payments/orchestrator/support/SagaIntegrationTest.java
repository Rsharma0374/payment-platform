package com.guardianservices.payments.orchestrator.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.guardianservices.payments.common.events.EventEnvelope;
import com.guardianservices.payments.common.events.Topics;
import com.guardianservices.payments.common.ids.Ids;
import com.guardianservices.payments.orchestrator.saga.SagaRow;
import com.guardianservices.payments.orchestrator.saga.SagaService;
import com.guardianservices.payments.orchestrator.saga.repository.SagaRepository;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Boots the orchestrator against real Postgres. Kafka is not used: events/replies are fed straight to
 * {@link SagaService} and the commands it issues are read back from the outbox, exactly as the relay would send them.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK, properties = {
        "spring.kafka.bootstrap-servers=localhost:1",
        "spring.kafka.producer.properties.max.block.ms=500",
        "spring.kafka.listener.auto-startup=false",
        "payments.outbox.poll-interval=1h",
        "payments.orchestrator.sweep-interval=1h"})
public abstract class SagaIntegrationTest {

    @Autowired protected SagaService service;
    @Autowired protected SagaRepository sagas;
    @Autowired protected JdbcTemplate jdbc;
    @Autowired protected ObjectMapper mapper;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        TestDatabase.register(registry);
    }

    // ------------------------------------------------------------------ inputs

    protected static String newTransferId() {
        return Ids.newId().toString();
    }

    protected EventEnvelope accepted(String transferId, long amount, String ownerCheck) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("transferId", transferId);
        p.put("endToEndId", "E2E-" + transferId.substring(0, 8));
        p.put("debtorAccount", "ACC-1001");
        p.put("creditorAccount", "ACC-1002");
        p.put("amountMinor", amount);
        p.put("currency", "INR");
        p.put("makerUserId", "maker1");
        p.put("ownerCheck", ownerCheck);
        return new EventEnvelope(Ids.newId(), "TransferAccepted", 1, Instant.now(), "corr-" + transferId, null, null,
                transferId, "payment-api", mapper.valueToTree(p));
    }

    /** Starts a saga for a fresh transfer and returns its id. */
    protected String start() {
        String id = newTransferId();
        service.start(accepted(id, 250_000, "ENFORCE"));
        return id;
    }

    /** A reply from a participant to the given command, echoing its commandId. */
    protected EventEnvelope reply(EventEnvelope command, String type, Map<String, ?> extra) {
        Map<String, Object> p = new LinkedHashMap<>(extra);
        p.put("commandId", command.eventId().toString());
        return new EventEnvelope(Ids.newId(), type, 1, Instant.now(), command.correlationId(),
                command.eventId().toString(), command.sagaId(), command.transferId(), "participant",
                mapper.valueToTree(p));
    }

    protected EventEnvelope reply(EventEnvelope command, String type) {
        return reply(command, type, Map.of());
    }

    protected EventEnvelope failure(EventEnvelope command, String type, String reason) {
        return reply(command, type, Map.of("reason", reason));
    }

    // ------------------------------------------------------------------ observing the outbox

    protected List<EventEnvelope> outbox(String transferId, String topic) {
        return jdbc.queryForList("SELECT payload::text FROM outbox WHERE key = ? AND topic = ? ORDER BY id",
                String.class, transferId, topic).stream().map(this::envelope).toList();
    }

    /** Every command issued so far (ledger and fraud topics), oldest first. */
    protected List<EventEnvelope> commands(String transferId) {
        return jdbc.queryForList("SELECT payload::text FROM outbox WHERE key = ? AND topic IN (?, ?) ORDER BY id",
                String.class, transferId, Topics.SAGA_COMMANDS_LEDGER, Topics.SAGA_COMMANDS_FRAUD)
                .stream().map(this::envelope).toList();
    }

    protected List<String> commandTypes(String transferId) {
        return commands(transferId).stream().map(EventEnvelope::type).toList();
    }

    protected EventEnvelope lastCommand(String transferId) {
        List<EventEnvelope> all = commands(transferId);
        return all.get(all.size() - 1);
    }

    protected List<String> reportedStatuses(String transferId) {
        return outbox(transferId, Topics.TRANSFER_STATUS).stream()
                .map(e -> e.payload().get("status").asText()).toList();
    }

    protected List<EventEnvelope> transferEvents(String transferId, String type) {
        return outbox(transferId, Topics.TRANSFER_EVENTS).stream().filter(e -> e.type().equals(type)).toList();
    }

    protected SagaRow saga(String transferId) {
        return sagas.findByTransfer(UUID.fromString(transferId)).orElseThrow();
    }

    protected EventEnvelope envelope(String json) {
        try {
            return mapper.readValue(json, EventEnvelope.class);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    protected static String text(JsonNode node, String field) {
        return node.hasNonNull(field) ? node.get(field).asText() : null;
    }

    // ------------------------------------------------------------------ drive helpers

    /** Replies success to the outstanding command and returns the command it triggers next (or null). */
    protected void succeed(String transferId, String replyType) {
        service.onReply(reply(lastCommand(transferId), replyType));
    }

    /** Drives HOLD, SCREEN, CAPTURE to the point where the saga awaits the CREDIT reply. */
    protected void reachCredit(String transferId) {
        succeed(transferId, "FundsHeld");
        succeed(transferId, "ScreeningApproved");
        succeed(transferId, "HoldCaptured");
    }
}
