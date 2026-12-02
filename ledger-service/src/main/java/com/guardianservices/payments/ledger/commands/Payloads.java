package com.guardianservices.payments.ledger.commands;

import java.util.Currency;
import java.util.regex.Pattern;

/** Command payload shapes and their validation. Invalid payloads are poison messages (DLQ). */
final class Payloads {

    private static final Pattern ACCOUNT = Pattern.compile("^ACC-\\d{4,12}$");

    /**
     * HoldFunds and CreditAccount: an account and an amount. {@code ownerRef} is optional: when HoldFunds carries it,
     * the account must belong to that owner (the maker); payment-api omits it for OPS-initiated transfers.
     */
    record AccountAmount(String accountId, long amountMinor, String currency, String ownerRef, String endToEndId) {
        AccountAmount {
            if (accountId == null || !ACCOUNT.matcher(accountId).matches()) {
                throw new IllegalArgumentException("Invalid accountId");
            }
            if (amountMinor <= 0) {
                throw new IllegalArgumentException("amountMinor must be positive");
            }
            requireCurrency(currency);
            requireEndToEndId(endToEndId);
        }
    }

    /** CaptureHold, ReleaseHold, ReverseCapture are addressed by the envelope's transferId alone. */
    record Empty() {
    }

    private static final Pattern END_TO_END = Pattern.compile("^[A-Za-z0-9._/-]{1,35}$");

    /** The payment's reference, optional on commands (legacy senders omit it) but strictly shaped when present. */
    static void requireEndToEndId(String endToEndId) {
        if (endToEndId != null && !END_TO_END.matcher(endToEndId).matches()) {
            throw new IllegalArgumentException("Invalid endToEndId");
        }
    }

    static void requireCurrency(String currency) {
        try {
            Currency.getInstance(currency);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Invalid currency");
        }
    }

    private Payloads() {
    }
}
