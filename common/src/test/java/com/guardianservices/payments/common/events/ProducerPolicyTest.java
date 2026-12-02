package com.guardianservices.payments.common.events;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class ProducerPolicyTest {

    private static EventEnvelope event(String type, String producer) {
        return new EventEnvelope(java.util.UUID.randomUUID(), type, 1, Instant.now(), "c", null, "s", "t", producer,
                JsonNodeFactory.instance.objectNode());
    }

    @Test
    void theLegitimateProducerOfEachTopicPasses() {
        assertThatCode(() -> {
            ProducerPolicy.check(Topics.SAGA_COMMANDS_LEDGER, event("HoldFunds", "orchestrator"));
            ProducerPolicy.check(Topics.SAGA_COMMANDS_FRAUD, event("ScreenTransfer", "orchestrator"));
            ProducerPolicy.check(Topics.SAGA_REPLIES, event("FundsHeld", "ledger-service"));
            ProducerPolicy.check(Topics.SAGA_REPLIES, event("ScreeningApproved", "fraud-screening"));
            ProducerPolicy.check(Topics.TRANSFER_STATUS, event("TransferStatusChanged", "orchestrator"));
            ProducerPolicy.check(Topics.TRANSFER_EVENTS, event("TransferAccepted", "payment-api"));
            ProducerPolicy.check(Topics.TRANSFER_EVENTS, event("TransferCompleted", "orchestrator"));
        }).doesNotThrowAnyException();
    }

    @Test
    void aServiceThatNeverWritesATopicCannotClaimToHaveDoneSo() {
        assertThatThrownBy(() -> ProducerPolicy.check(Topics.SAGA_COMMANDS_LEDGER, event("CaptureHold", "payment-api")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ProducerPolicy.check(Topics.SAGA_COMMANDS_LEDGER, event("CaptureHold", "ledger-service")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ProducerPolicy.check(Topics.SAGA_REPLIES, event("FundsHeld", "orchestrator")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ProducerPolicy.check(Topics.TRANSFER_STATUS, event("TransferStatusChanged", "payment-api")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aMissingOrGarbageProducerIsRefusedAndNeverEchoedRaw() {
        assertThatThrownBy(() -> ProducerPolicy.check(Topics.SAGA_REPLIES, event("FundsHeld", null)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ProducerPolicy.check(Topics.SAGA_REPLIES, event("FundsHeld", "x\nFORGED LOG LINE")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageNotContaining("\n");
    }

    @Test
    void onlyPaymentApiMayProduceTransferAcceptedEvenThoughTheOrchestratorWritesTheSameTopic() {
        assertThatThrownBy(() -> ProducerPolicy.check(Topics.TRANSFER_EVENTS, event("TransferAccepted", "orchestrator")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("TransferAccepted");
    }

    @Test
    void topicsWithoutAPolicyAreNotChecked() {
        assertThatCode(() -> ProducerPolicy.check(Topics.AUDIT, event("AuditRecorded", "anything"))).doesNotThrowAnyException();
    }
}
