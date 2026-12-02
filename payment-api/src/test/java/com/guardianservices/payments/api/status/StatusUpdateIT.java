package com.guardianservices.payments.api.status;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.equalTo;

import com.guardianservices.payments.api.support.PaymentApiTest;
import com.guardianservices.payments.common.events.EventEnvelope;
import com.guardianservices.payments.common.ids.Ids;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class StatusUpdateIT extends PaymentApiTest {

    @Autowired StatusUpdateService service;
    @Autowired MeterRegistry meters;

    private EventEnvelope statusEvent(String transferId, String status) {
        return new EventEnvelope(Ids.newId(), "TransferStatusChanged", 1, Instant.now(), "corr", null, "saga",
                transferId, "orchestrator", mapper.valueToTree(Map.of("status", status)));
    }

    private String status(String id) {
        return jdbc.queryForObject("SELECT status FROM transfers WHERE transfer_id = ?::uuid", String.class, id);
    }

    @Test
    void theOrchestratorDrivesTheTransferThroughItsLifecycleAndTheClientSeesIt() {
        String maker = user("maker");
        String id = newTransfer(maker, 100);
        double completedBefore = meters.counter("payments.transfers", "status", "COMPLETED").count();

        for (String s : new String[] {"FUNDS_HELD", "SCREENED", "CAPTURED", "CREDITED", "COMPLETED"}) {
            service.apply(statusEvent(id, s));
            as(maker, "MAKER").get("/api/v1/transfers/{id}", id).then().body("status", equalTo(s));
        }
        assertThat(count("SELECT count(*) FROM audit_log WHERE resource_id = ? AND action = 'TRANSFER_STATUS_CHANGED'",
                id)).isEqualTo(5);
        assertThat(meters.counter("payments.transfers", "status", "COMPLETED").count())
                .isEqualTo(completedBefore + 1);
    }

    @Test
    void fraudHoldAndFailureReasonAreRecorded() {
        String id = newTransfer(user("maker"), 100);
        service.apply(statusEvent(id, "FUNDS_HELD"));
        service.apply(statusEvent(id, "FRAUD_HOLD"));
        assertThat(status(id)).isEqualTo("FRAUD_HOLD");
        service.apply(new EventEnvelope(Ids.newId(), "TransferStatusChanged", 1, Instant.now(), "c", null, "s", id,
                "orchestrator", mapper.valueToTree(Map.of("status", "FAILED", "reason", "INSUFFICIENT_FUNDS"))));
        assertThat(status(id)).isEqualTo("FAILED");
        assertThat(jdbc.queryForObject("SELECT status_reason FROM transfers WHERE transfer_id = ?::uuid", String.class,
                id)).isEqualTo("INSUFFICIENT_FUNDS");
    }

    @Test
    void aRedeliveredEventIsAppliedOnlyOnce() {
        String id = newTransfer(user("maker"), 100);
        EventEnvelope e = statusEvent(id, "FUNDS_HELD");
        service.apply(e);
        long version = jdbc.queryForObject("SELECT version FROM transfers WHERE transfer_id = ?::uuid", Long.class, id);

        service.apply(e);
        service.apply(e);

        assertThat(jdbc.queryForObject("SELECT version FROM transfers WHERE transfer_id = ?::uuid", Long.class, id))
                .isEqualTo(version);
        assertThat(count("SELECT count(*) FROM audit_log WHERE resource_id = ? AND action = 'TRANSFER_STATUS_CHANGED'",
                id)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM processed_events WHERE event_id = ?::uuid", e.eventId().toString()))
                .isEqualTo(1);
    }

    @Test
    void terminalStatesNeverRegressAndUnapprovedTransfersIgnoreStatusEvents() {
        String id = newTransfer(user("maker"), 100);
        service.apply(statusEvent(id, "COMPLETED"));
        service.apply(statusEvent(id, "FAILED"));
        service.apply(statusEvent(id, "FUNDS_HELD"));
        assertThat(status(id)).isEqualTo("COMPLETED");

        String pending = submit(user("maker"), body(THRESHOLD)).then().extract().path("transferId");
        service.apply(statusEvent(pending, "FUNDS_HELD"));
        assertThat(status(pending)).isEqualTo("PENDING_APPROVAL");
    }

    @Test
    void invalidEventsAreRejectedSoTheyReachTheDlq() {
        String id = newTransfer(user("maker"), 100);
        assertThatThrownBy(() -> service.apply(statusEvent(id, "NOT_A_STATUS")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.apply(statusEvent(id, "ACCEPTED")))        // not the orchestrator's to set
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.apply(statusEvent(id, "REJECTED"))).isInstanceOf(IllegalArgumentException.class);
        EventEnvelope wrongType = new EventEnvelope(Ids.newId(), "SomethingElse", 1, Instant.now(), "c", null, "s", id,
                "x", mapper.valueToTree(Map.of("status", "FUNDS_HELD")));
        assertThatThrownBy(() -> service.apply(wrongType)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.apply(statusEvent(UUID.randomUUID().toString(), "FUNDS_HELD")))
                .isInstanceOf(IllegalStateException.class);
        assertThat(status(id)).isEqualTo("ACCEPTED");
        // a rejected event must not be remembered as processed (it can be replayed from the DLQ)
        EventEnvelope good = statusEvent(UUID.randomUUID().toString(), "FUNDS_HELD");
        assertThatThrownBy(() -> service.apply(good)).isInstanceOf(IllegalStateException.class);
        assertThat(count("SELECT count(*) FROM processed_events WHERE event_id = ?::uuid", good.eventId().toString()))
                .isZero();
    }
}
