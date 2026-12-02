package com.guardianservices.payments.fraud.admin.dto;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;

public record ChangeResponse(String changeId, String target, String operation, String subject, JsonNode proposed,
                             JsonNode before, JsonNode after, String reason, String status, String requestedBy,
                             String decidedBy, Instant createdAt, Instant decidedAt) {
}
