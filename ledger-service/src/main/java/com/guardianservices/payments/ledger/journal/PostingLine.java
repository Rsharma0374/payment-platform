package com.guardianservices.payments.ledger.journal;

public record PostingLine(String accountId, Direction direction, long amountMinor, String currency) {

    public static PostingLine debit(String accountId, long amountMinor, String currency) {
        return new PostingLine(accountId, Direction.DR, amountMinor, currency);
    }

    public static PostingLine credit(String accountId, long amountMinor, String currency) {
        return new PostingLine(accountId, Direction.CR, amountMinor, currency);
    }
}
