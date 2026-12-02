package com.guardianservices.payments.fraud.holdqueue.dto;

import com.guardianservices.payments.fraud.holdqueue.HoldRow;
import java.time.Instant;

public record HoldResponse(String holdId, String transferId, String makerUserId, String debtorAccount,
                           String creditorAccount, long amountMinor, String currency, String status, String reason,
                           Instant createdAt, String resolvedBy, Instant resolvedAt, String resolution) {

    public static HoldResponse of(HoldRow h) {
        return new HoldResponse(h.holdId().toString(), h.transferId(), h.makerUserId(), h.debtorAccount(),
                h.creditorAccount(), h.amountMinor(), h.currency(), h.status(), h.reason(), h.createdAt(),
                h.resolvedBy(), h.resolvedAt(), h.resolution());
    }
}
