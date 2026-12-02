package com.guardianservices.payments.recon.ledger;

/** Supplies the bearer token reconciliation presents to the ledger (a UAM service account with the OPS role). */
public interface ServiceTokenProvider {

    String token();

    /** Drops the cached token, e.g. after the ledger answered 401. */
    void invalidate();
}
