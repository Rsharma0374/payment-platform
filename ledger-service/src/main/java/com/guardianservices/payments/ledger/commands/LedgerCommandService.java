package com.guardianservices.payments.ledger.commands;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.guardianservices.payments.common.events.EventEnvelope;
import com.guardianservices.payments.common.events.Topics;
import com.guardianservices.payments.common.ids.Ids;
import com.guardianservices.payments.common.outbox.OutboxWriter;
import com.guardianservices.payments.ledger.account.AccountRow;
import com.guardianservices.payments.ledger.account.AccountStatus;
import com.guardianservices.payments.ledger.account.OptimisticConflictException;
import com.guardianservices.payments.ledger.account.repository.AccountRepository;
import com.guardianservices.payments.ledger.config.LedgerProperties;
import com.guardianservices.payments.ledger.hold.HoldRepository;
import com.guardianservices.payments.ledger.hold.HoldRow;
import com.guardianservices.payments.ledger.journal.Direction;
import com.guardianservices.payments.ledger.journal.JournalKind;
import com.guardianservices.payments.ledger.journal.JournalRepository;
import com.guardianservices.payments.ledger.journal.JournalService;
import com.guardianservices.payments.ledger.journal.PostingLine;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Handles one ledger command in one DB transaction: de-duplicate, apply the business write, store the
 * reply with the processed-command row and write the reply to the outbox (ARCHITECTURE 6.3, 7.2).
 */
@Slf4j
@Service
public class LedgerCommandService {

    static final String PRODUCER = "ledger-service";
    private static final String SYSTEM = "system:orchestrator";

    private final AccountRepository accounts;
    private final HoldRepository holds;
    private final JournalService journal;
    private final JournalRepository journalRepo;
    private final OutboxWriter outbox;
    private final JdbcClient jdbc;
    private final ObjectMapper mapper;
    private final LedgerProperties props;

    public LedgerCommandService(AccountRepository accounts, HoldRepository holds, JournalService journal,
                                JournalRepository journalRepo, OutboxWriter outbox, JdbcClient jdbc,
                                ObjectMapper mapper, LedgerProperties props) {
        this.accounts = accounts;
        this.holds = holds;
        this.journal = journal;
        this.journalRepo = journalRepo;
        this.outbox = outbox;
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.props = props;
    }

    /** A reply before it is wrapped in an envelope. */
    private record Reply(String type, ObjectNode payload) {
    }

    @Transactional
    public void handle(EventEnvelope cmd) {
        requireTransfer(cmd);
        UUID commandId = cmd.eventId();
        // Claims the command id; waits if a concurrent delivery holds it and returns 0 once that commits.
        int claimed = jdbc.sql("INSERT INTO processed_commands (command_id, processed_at) VALUES (:c, now()) "
                + "ON CONFLICT DO NOTHING").param("c", commandId).update();
        if (claimed == 0) {
            replayStoredReply(cmd);
            return;
        }
        Reply reply = dispatch(cmd);
        EventEnvelope envelope = envelope(cmd, reply);
        storeReply(commandId, envelope);
        outbox.write(Topics.SAGA_REPLIES, cmd.transferId(), envelope);
    }

    /** Called after optimistic retries are exhausted: the command fails cleanly (README failure table). */
    @Transactional
    public void rejectAfterContention(EventEnvelope cmd) {
        requireTransfer(cmd);
        int claimed = jdbc.sql("INSERT INTO processed_commands (command_id, processed_at) VALUES (:c, now()) "
                + "ON CONFLICT DO NOTHING").param("c", cmd.eventId()).update();
        if (claimed == 0) {
            replayStoredReply(cmd);
            return;
        }
        EventEnvelope envelope = envelope(cmd, failure(failureTypeFor(cmd.type()), "CONTENTION"));
        storeReply(cmd.eventId(), envelope);
        outbox.write(Topics.SAGA_REPLIES, cmd.transferId(), envelope);
        log.warn("Command {} rejected after optimistic-lock contention", cmd.eventId());
    }

    private Reply dispatch(EventEnvelope cmd) {
        return switch (cmd.type()) {
            case "HoldFunds" -> holdFunds(cmd, parse(cmd, Payloads.AccountAmount.class));
            case "CaptureHold" -> captureHold(cmd);
            case "CreditAccount" -> creditAccount(cmd, parse(cmd, Payloads.AccountAmount.class));
            case "ReleaseHold" -> releaseHold(cmd);
            case "ReverseCapture" -> reverseCapture(cmd);
            default -> throw new IllegalArgumentException("Unknown ledger command: " + cmd.type());
        };
    }

    // ---- HoldFunds -------------------------------------------------------------------------------

    private Reply holdFunds(EventEnvelope cmd, Payloads.AccountAmount p) {
        Optional<AccountRow> found = accounts.find(p.accountId());
        if (found.isEmpty()) {
            return failure("HoldRejected", "ACCOUNT_NOT_FOUND");
        }
        AccountRow acc = found.get();
        if (acc.status() != AccountStatus.ACTIVE) {
            return failure("HoldRejected", acc.status() == AccountStatus.FROZEN ? "ACCOUNT_FROZEN" : "ACCOUNT_CLOSED");
        }
        if (!acc.currency().equals(p.currency())) {
            return failure("HoldRejected", "CURRENCY_MISMATCH");
        }
        if (p.ownerRef() != null && !p.ownerRef().equals(acc.ownerRef())) {
            return failure("HoldRejected", "ACCOUNT_NOT_OWNED");
        }
        Optional<HoldRow> existing = holds.findByTransferForUpdate(cmd.transferId());
        if (existing.isPresent() && "ACTIVE".equals(existing.get().status())) {
            return reply("FundsHeld", Map.of("holdId", existing.get().holdId(), "accountId", p.accountId()));
        }
        if (acc.available() < p.amountMinor()) {
            return failure("HoldRejected", "INSUFFICIENT_FUNDS");
        }
        UUID holdId = Ids.newId();
        holds.insert(holdId, p.accountId(), p.amountMinor(), p.currency(), cmd.transferId());
        accounts.applyDelta(acc, 0, p.amountMinor());
        return reply("FundsHeld", Map.of("holdId", holdId.toString(), "accountId", p.accountId()));
    }

    // ---- CaptureHold -----------------------------------------------------------------------------

    private Reply captureHold(EventEnvelope cmd) {
        Optional<HoldRow> found = holds.findByTransferForUpdate(cmd.transferId());
        if (found.isEmpty()) {
            return failure("CaptureFailed", "HOLD_NOT_FOUND");
        }
        HoldRow hold = found.get();
        if (!"ACTIVE".equals(hold.status())) {
            return failure("CaptureFailed", "HOLD_NOT_ACTIVE");
        }
        String inFlight = props.inFlightAccount(hold.currency());
        if (inFlight == null || accounts.find(inFlight).isEmpty()) {
            return failure("CaptureFailed", "IN_FLIGHT_ACCOUNT_MISSING");
        }
        UUID entryId = journal.post(cmd.eventId(), cmd.transferId(), JournalKind.TRANSFER, null, "CAPTURE", SYSTEM,
                List.of(PostingLine.debit(hold.accountId(), hold.amountMinor(), hold.currency()),
                        PostingLine.credit(inFlight, hold.amountMinor(), hold.currency())),
                Map.of(hold.accountId(), -hold.amountMinor()), endToEnd(cmd));
        holds.resolve(hold.holdId(), "CAPTURED");
        return reply("HoldCaptured", Map.of("entryId", entryId.toString(), "holdId", hold.holdId()));
    }

    // ---- CreditAccount ---------------------------------------------------------------------------

    private Reply creditAccount(EventEnvelope cmd, Payloads.AccountAmount p) {
        Optional<AccountRow> found = accounts.find(p.accountId());
        if (found.isEmpty()) {
            return failure("CreditFailed", "ACCOUNT_NOT_FOUND");
        }
        AccountRow creditor = found.get();
        if (creditor.status() != AccountStatus.ACTIVE) {
            return failure("CreditFailed", "ACCOUNT_" + creditor.status());
        }
        if (!creditor.currency().equals(p.currency())) {
            return failure("CreditFailed", "CURRENCY_MISMATCH");
        }
        Optional<UUID> capture = journalRepo.findEntryId(cmd.transferId(), "CAPTURE");
        if (capture.isEmpty()) {
            return failure("CreditFailed", "CAPTURE_NOT_FOUND");
        }
        if (journalRepo.findEntryId(cmd.transferId(), "CREDIT").isPresent()) {
            return failure("CreditFailed", "ALREADY_CREDITED");
        }
        if (journalRepo.findReversalOf(capture.get()).isPresent()) {
            return failure("CreditFailed", "CAPTURE_REVERSED");
        }
        PostingLine captured = journalRepo.findPosting(capture.get(), Direction.CR).orElseThrow();
        if (captured.amountMinor() != p.amountMinor() || !captured.currency().equals(p.currency())) {
            return failure("CreditFailed", "AMOUNT_MISMATCH");
        }
        UUID entryId = journal.post(cmd.eventId(), cmd.transferId(), JournalKind.TRANSFER, null, "CREDIT", SYSTEM,
                List.of(PostingLine.debit(captured.accountId(), p.amountMinor(), p.currency()),
                        PostingLine.credit(p.accountId(), p.amountMinor(), p.currency())),
                Map.of(), endToEnd(cmd));
        return reply("AccountCredited", Map.of("entryId", entryId.toString(), "accountId", p.accountId()));
    }

    // ---- ReleaseHold -----------------------------------------------------------------------------

    private Reply releaseHold(EventEnvelope cmd) {
        Optional<HoldRow> found = holds.findByTransferForUpdate(cmd.transferId());
        if (found.isEmpty()) {
            return reply("HoldReleased", Map.of("released", false, "reason", "NO_HOLD"));
        }
        HoldRow hold = found.get();
        switch (hold.status()) {
            case "RELEASED":
                return reply("HoldReleased", Map.of("released", true, "holdId", hold.holdId()));
            case "CAPTURED":
                return failure("ReleaseFailed", "HOLD_CAPTURED");
            default:
                AccountRow acc = accounts.find(hold.accountId()).orElseThrow();
                accounts.applyDelta(acc, 0, -hold.amountMinor());
                holds.resolve(hold.holdId(), "RELEASED");
                return reply("HoldReleased", Map.of("released", true, "holdId", hold.holdId()));
        }
    }

    // ---- ReverseCapture --------------------------------------------------------------------------

    private Reply reverseCapture(EventEnvelope cmd) {
        Optional<UUID> capture = journalRepo.findEntryId(cmd.transferId(), "CAPTURE");
        if (capture.isEmpty()) {
            return failure("ReverseFailed", "CAPTURE_NOT_FOUND");
        }
        Optional<UUID> already = journalRepo.findReversalOf(capture.get());
        if (already.isPresent()) {
            return reply("CaptureReversed", Map.of("entryId", already.get().toString()));
        }
        if (journalRepo.findEntryId(cmd.transferId(), "CREDIT").isPresent()) {
            return failure("ReverseFailed", "CREDIT_POSTED");
        }
        PostingLine debtor = journalRepo.findPosting(capture.get(), Direction.DR).orElseThrow();
        PostingLine inFlight = journalRepo.findPosting(capture.get(), Direction.CR).orElseThrow();
        UUID entryId = journal.post(cmd.eventId(), cmd.transferId(), JournalKind.REVERSAL, capture.get(),
                "REVERSE_CAPTURE", SYSTEM,
                List.of(PostingLine.debit(inFlight.accountId(), debtor.amountMinor(), debtor.currency()),
                        PostingLine.credit(debtor.accountId(), debtor.amountMinor(), debtor.currency())),
                Map.of(), endToEnd(cmd));
        return reply("CaptureReversed", Map.of("entryId", entryId.toString()));
    }

    // ---- helpers ---------------------------------------------------------------------------------

    private void replayStoredReply(EventEnvelope cmd) {
        String stored = jdbc.sql("SELECT reply::text FROM processed_commands WHERE command_id = :c")
                .param("c", cmd.eventId()).query(String.class).optional().orElse(null);
        if (stored == null) {
            // The claiming transaction rolled back after we saw its row: let the caller retry.
            throw new OptimisticConflictException("Command " + cmd.eventId() + " is being processed concurrently");
        }
        try {
            EventEnvelope original = mapper.readValue(stored, EventEnvelope.class);
            // Fresh event id: consumers de-duplicate on it, and the saga ignores replies it no longer awaits.
            EventEnvelope again = new EventEnvelope(Ids.newId(), original.type(), original.version(), Instant.now(),
                    original.correlationId(), original.causationId(), original.sagaId(), original.transferId(),
                    original.producer(), original.payload());
            outbox.write(Topics.SAGA_REPLIES, cmd.transferId(), again);
            log.info("Duplicate command {} ({}): stored reply re-sent", cmd.eventId(), cmd.type());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Corrupt stored reply for command " + cmd.eventId(), e);
        }
    }

    private void storeReply(UUID commandId, EventEnvelope envelope) {
        try {
            jdbc.sql("UPDATE processed_commands SET reply = CAST(:r AS jsonb) WHERE command_id = :c")
                    .param("r", mapper.writeValueAsString(envelope)).param("c", commandId).update();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialise reply", e);
        }
    }

    private EventEnvelope envelope(EventEnvelope cmd, Reply reply) {
        reply.payload().put("commandId", cmd.eventId().toString());
        return EventEnvelope.of(reply.type(), PRODUCER, cmd.correlationId(), cmd.eventId().toString(),
                cmd.sagaId(), cmd.transferId(), reply.payload());
    }

    private Reply reply(String type, Map<String, ?> fields) {
        ObjectNode node = mapper.createObjectNode();
        fields.forEach((k, v) -> node.set(k, mapper.valueToTree(v)));
        return new Reply(type, node);
    }

    private Reply failure(String type, String reason) {
        return reply(type, Map.of("reason", reason));
    }

    static String failureTypeFor(String commandType) {
        return switch (commandType) {
            case "HoldFunds" -> "HoldRejected";
            case "CaptureHold" -> "CaptureFailed";
            case "CreditAccount" -> "CreditFailed";
            case "ReleaseHold" -> "ReleaseFailed";
            case "ReverseCapture" -> "ReverseFailed";
            default -> throw new IllegalArgumentException("Unknown ledger command: " + commandType);
        };
    }

    private <T> T parse(EventEnvelope cmd, Class<T> type) {
        try {
            return mapper.treeToValue(cmd.payload(), type);
        } catch (JsonProcessingException | RuntimeException e) {
            throw new IllegalArgumentException("Invalid payload for " + cmd.type(), e);
        }
    }

    /** The payment's endToEndId from the command payload, or null if the sender did not supply one. */
    private static String endToEnd(EventEnvelope cmd) {
        String e2e = cmd.payload() != null && cmd.payload().hasNonNull("endToEndId")
                ? cmd.payload().get("endToEndId").asText() : null;
        Payloads.requireEndToEndId(e2e);
        return e2e;
    }

    private static void requireTransfer(EventEnvelope cmd) {
        if (cmd.eventId() == null || cmd.type() == null || cmd.transferId() == null || cmd.transferId().isBlank()) {
            throw new IllegalArgumentException("Command needs eventId, type and transferId");
        }
    }
}
