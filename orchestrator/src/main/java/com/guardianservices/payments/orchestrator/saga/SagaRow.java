package com.guardianservices.payments.orchestrator.saga;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.UUID;

/** One {@code sagas} row: the entire state of a transfer's orchestration. */
public record SagaRow(UUID sagaId, UUID transferId, SagaStep step, SagaStatus status, UUID lastCommandId,
                      Instant lastCommandSentAt, int attempts, String correlationId, String failureReason,
                      JsonNode context) {
}
