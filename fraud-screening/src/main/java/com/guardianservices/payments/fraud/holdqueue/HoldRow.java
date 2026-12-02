package com.guardianservices.payments.fraud.holdqueue;

import java.time.Instant;
import java.util.UUID;

public record HoldRow(UUID holdId, String transferId, UUID commandId, String sagaId, String correlationId,
                      String makerUserId, String debtorAccount, String creditorAccount, long amountMinor,
                      String currency, String status, String reason, Instant createdAt, String resolvedBy,
                      Instant resolvedAt, String resolution) {
}
