package com.guardianservices.payments.orchestrator.saga;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.guardianservices.payments.common.events.EventEnvelope;
import com.guardianservices.payments.common.ids.Ids;
import com.guardianservices.payments.orchestrator.support.SagaIntegrationTest;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** README: "Kafka redelivers a command" / "Outbox relay crashes after publish" from the orchestrator's side. */
class SagaIdempotencyIT extends SagaIntegrationTest {

    @Test
    void aRedeliveredTransferAcceptedStartsExactlyOneSaga() {
        String id = newTransferId();
        EventEnvelope accepted = accepted(id, 100, "ENFORCE");

        service.start(accepted);
        service.start(accepted);                                    // same event delivered twice
        service.start(accepted(id, 100, "ENFORCE"));                // same transfer, different event id

        assertThat(jdbc.queryForObject("SELECT count(*) FROM sagas WHERE transfer_id = ?::uuid", Integer.class, id))
                .isEqualTo(1);
        assertThat(commandTypes(id)).containsExactly("HoldFunds");
    }

    @Test
    void aRedeliveredReplyAdvancesTheSagaOnce() {
        String id = start();
        EventEnvelope held = reply(lastCommand(id), "FundsHeld");

        service.onReply(held);
        service.onReply(held);
        service.onReply(held);

        assertThat(saga(id).step()).isEqualTo(SagaStep.SCREEN);
        assertThat(commandTypes(id)).containsExactly("HoldFunds", "ScreenTransfer");
        assertThat(reportedStatuses(id)).containsExactly("FUNDS_HELD");
    }

    @Test
    void aSecondReplyForTheSameCommandWithAFreshEventIdIsStale() {
        // the ledger re-sends its stored reply with a new event id when it sees a duplicate command
        String id = start();
        EventEnvelope hold = lastCommand(id);
        service.onReply(reply(hold, "FundsHeld"));
        service.onReply(reply(hold, "FundsHeld"));

        assertThat(saga(id).step()).isEqualTo(SagaStep.SCREEN);
        assertThat(commandTypes(id)).containsExactly("HoldFunds", "ScreenTransfer");
        assertThat(reportedStatuses(id)).containsExactly("FUNDS_HELD");
    }

    @Test
    void repliesToEarlierCommandsAreIgnoredOnceTheSagaMovedOn() {
        String id = start();
        EventEnvelope hold = lastCommand(id);
        succeed(id, "FundsHeld");
        succeed(id, "ScreeningApproved");

        service.onReply(failure(hold, "HoldRejected", "INSUFFICIENT_FUNDS"));      // late, for the first command

        assertThat(saga(id).status()).isEqualTo(SagaStatus.RUNNING);
        assertThat(saga(id).step()).isEqualTo(SagaStep.CAPTURE);
    }

    @Test
    void aHeldReplyArrivingAfterApprovalCannotRePauseTheSaga() {
        String id = start();
        succeed(id, "FundsHeld");
        EventEnvelope screen = lastCommand(id);
        service.onReply(reply(screen, "ScreeningHeld"));
        service.onReply(reply(screen, "ScreeningApproved"));
        assertThat(saga(id).step()).isEqualTo(SagaStep.CAPTURE);

        service.onReply(reply(screen, "ScreeningHeld"));                           // delayed duplicate

        assertThat(saga(id).status()).isEqualTo(SagaStatus.RUNNING);
        assertThat(saga(id).step()).isEqualTo(SagaStep.CAPTURE);
        assertThat(reportedStatuses(id)).containsExactly("FUNDS_HELD", "FRAUD_HOLD", "SCREENED");
    }

    @Test
    void repliesForFinishedOrUnknownSagasChangeNothing() {
        String id = start();
        EventEnvelope hold = lastCommand(id);
        service.onReply(failure(hold, "HoldRejected", "INSUFFICIENT_FUNDS"));
        long outbox = jdbc.queryForObject("SELECT count(*) FROM outbox WHERE key = ?", Long.class, id);

        service.onReply(reply(hold, "FundsHeld"));                                 // saga already FAILED

        assertThat(saga(id).status()).isEqualTo(SagaStatus.FAILED);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE key = ?", Long.class, id)).isEqualTo(outbox);

        EventEnvelope orphan = new EventEnvelope(Ids.newId(), "FundsHeld", 1, Instant.now(), "c", null, "s",
                newTransferId(), "ledger-service", mapper.valueToTree(Map.of("commandId", Ids.newId().toString())));
        service.onReply(orphan);                                                   // no saga: ignored, not an error
    }

    @Test
    void aReplyTheCurrentStepDoesNotExpectIsIgnored() {
        String id = start();
        service.onReply(reply(lastCommand(id), "AccountCredited"));                // wrong type for HOLD_FUNDS
        assertThat(saga(id).step()).isEqualTo(SagaStep.HOLD_FUNDS);
        assertThat(commandTypes(id)).containsExactly("HoldFunds");
    }

    @Test
    void malformedMessagesAreRejectedSoTheyReachTheDlqAndAreNotRemembered() {
        String id = start();
        EventEnvelope hold = lastCommand(id);
        EventEnvelope noCommandId = new EventEnvelope(Ids.newId(), "FundsHeld", 1, Instant.now(), "c", null, "s", id,
                "ledger-service", mapper.valueToTree(Map.of("holdId", "x")));
        assertThatThrownBy(() -> service.onReply(noCommandId)).isInstanceOf(IllegalArgumentException.class);

        EventEnvelope noPayload = new EventEnvelope(Ids.newId(), "FundsHeld", 1, Instant.now(), "c", null, "s", id,
                "ledger-service", null);
        assertThatThrownBy(() -> service.onReply(noPayload)).isInstanceOf(IllegalArgumentException.class);

        EventEnvelope badUuid = new EventEnvelope(Ids.newId(), "FundsHeld", 1, Instant.now(), "c", null, "s", id,
                "ledger-service", mapper.valueToTree(Map.of("commandId", "not-a-uuid")));
        assertThatThrownBy(() -> service.onReply(badUuid)).isInstanceOf(IllegalArgumentException.class);

        for (String field : new String[] {"debtorAccount", "creditorAccount", "currency", "makerUserId"}) {
            Map<String, Object> p = new java.util.LinkedHashMap<>(Map.of("debtorAccount", "ACC-1", "creditorAccount",
                    "ACC-2", "currency", "INR", "makerUserId", "m", "amountMinor", 5));
            p.remove(field);
            EventEnvelope bad = new EventEnvelope(Ids.newId(), "TransferAccepted", 1, Instant.now(), "c", null, null,
                    newTransferId(), "payment-api", mapper.valueToTree(p));
            assertThatThrownBy(() -> service.start(bad)).as(field).isInstanceOf(IllegalArgumentException.class);
        }
        for (Object amount : new Object[] {0, -5, "100", 10.5}) {
            EventEnvelope bad = new EventEnvelope(Ids.newId(), "TransferAccepted", 1, Instant.now(), "c", null, null,
                    newTransferId(), "payment-api", mapper.valueToTree(Map.of("debtorAccount", "ACC-1",
                            "creditorAccount", "ACC-2", "currency", "INR", "makerUserId", "m", "amountMinor", amount)));
            assertThatThrownBy(() -> service.start(bad)).as("amount " + amount)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        // the saga is untouched and still answers a good reply
        service.onReply(reply(hold, "FundsHeld"));
        assertThat(saga(id).step()).isEqualTo(SagaStep.SCREEN);
    }

    @Test
    void eventsOtherThanTransferAcceptedNeverStartASaga() {
        String id = newTransferId();
        EventEnvelope other = new EventEnvelope(Ids.newId(), "TransferCompleted", 1, Instant.now(), "c", null, null, id,
                "orchestrator", mapper.valueToTree(Map.of("x", 1)));
        service.start(other);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM sagas WHERE transfer_id = ?::uuid", Integer.class, id))
                .isZero();
    }
}
