package com.guardianservices.payments.ledger.account;

/** Snapshot of an {@code accounts} row. Balances are long minor units. */
public record AccountRow(String accountId, String ownerRef, String currency, AccountType type,
                         AccountStatus status, long postedBalance, long heldBalance, long version) {

    public long available() {
        return postedBalance - heldBalance;
    }
}
