package com.guardianservices.payments.api.transfer.dto;

import com.guardianservices.payments.api.transfer.TransferRow;
import java.time.Instant;

public record TransferResponse(String transferId, String endToEndId, String debtorAccount, String creditorAccount,
                               InstructedAmount instructedAmount, String remittanceInfo, String status,
                               String statusReason, String makerUserId, Instant createdAt, Instant updatedAt,
                               Instant expiresAt) {

    public static TransferResponse of(TransferRow t) {
        return new TransferResponse(t.transferId().toString(), t.endToEndId(), t.debtorAccount(),
                t.creditorAccount(), new InstructedAmount(t.amountMinor(), t.currency()), t.remittanceInfo(),
                t.status().name(), t.statusReason(), t.makerUserId(), t.createdAt(), t.updatedAt(), t.expiresAt());
    }
}
