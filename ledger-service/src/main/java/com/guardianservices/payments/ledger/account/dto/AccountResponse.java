package com.guardianservices.payments.ledger.account.dto;

public record AccountResponse(String accountId, String ownerRef, String currency, String type, String status) {
}
