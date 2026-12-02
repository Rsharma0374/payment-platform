package com.guardianservices.payments.ledger.hold;

public record HoldRow(String holdId, String accountId, long amountMinor, String currency,
                      String transferId, String status) {
}
