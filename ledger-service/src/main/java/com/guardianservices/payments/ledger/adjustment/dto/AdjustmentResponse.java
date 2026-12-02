package com.guardianservices.payments.ledger.adjustment.dto;

public record AdjustmentResponse(String adjustmentId, String debitAccount, String creditAccount, long amountMinor,
                                 String currency, String reason, String status, String requestedBy,
                                 String decidedBy, String entryId) {
}
