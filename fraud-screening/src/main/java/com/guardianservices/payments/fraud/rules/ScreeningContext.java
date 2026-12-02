package com.guardianservices.payments.fraud.rules;

import java.time.Instant;

/** The facts about one ScreenTransfer command that rules look at. {@code creditorName} is optional. */
public record ScreeningContext(String transferId, String debtorAccount, String creditorAccount, String creditorName,
                               long amountMinor, String currency, String makerUserId, Instant now) {
}
