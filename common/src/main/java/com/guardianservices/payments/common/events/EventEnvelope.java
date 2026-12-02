package com.guardianservices.payments.common.events;

import com.fasterxml.jackson.databind.JsonNode;
import com.guardianservices.payments.common.ids.Ids;
import java.time.Instant;
import java.util.UUID;

/** Envelope for every command, reply and event (ARCHITECTURE.md section 7.3). */
public record EventEnvelope(
        UUID eventId,
        String type,
        int version,
        Instant occurredAt,
        String correlationId,
        String causationId,
        String sagaId,
        String transferId,
        String producer,
        JsonNode payload) {

    public static EventEnvelope of(String type, String producer, String correlationId, String causationId,
                                   String sagaId, String transferId, JsonNode payload) {
        return new EventEnvelope(Ids.newId(), type, 1, Instant.now(), correlationId, causationId,
                sagaId, transferId, producer, payload);
    }
}
