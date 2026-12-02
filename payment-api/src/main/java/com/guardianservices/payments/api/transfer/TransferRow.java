package com.guardianservices.payments.api.transfer;

import java.time.Instant;
import java.util.UUID;

/** A {@code transfers} row. */
public record TransferRow(UUID transferId, String endToEndId, String debtorAccount, String creditorAccount,
                          long amountMinor, String currency, String remittanceInfo, TransferStatus status,
                          String statusReason, String makerUserId, String ownerRef, String ownerCheck,
                          String correlationId, Instant expiresAt, Instant createdAt, Instant updatedAt,
                          long version) {
}
