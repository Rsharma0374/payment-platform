package com.guardianservices.payments.fraud.rules;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class BeneficiaryRepository {

    private final JdbcClient jdbc;

    public BeneficiaryRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public boolean exists(String debtor, String creditor) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM beneficiaries WHERE debtor_account = :d AND creditor_account = :c)")
                .param("d", debtor).param("c", creditor).query(Boolean.class).single();
    }

    /** Called when a transfer to this creditor is approved. Recording twice changes nothing. */
    public void record(String debtor, String creditor, String transferId) {
        jdbc.sql("INSERT INTO beneficiaries (debtor_account, creditor_account, first_transfer_id) "
                        + "VALUES (:d, :c, :t) ON CONFLICT DO NOTHING")
                .param("d", debtor).param("c", creditor).param("t", transferId).update();
    }
}
