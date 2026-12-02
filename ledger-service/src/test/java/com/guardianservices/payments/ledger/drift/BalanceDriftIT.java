package com.guardianservices.payments.ledger.drift;

import static org.assertj.core.api.Assertions.assertThat;

import com.guardianservices.payments.ledger.support.LedgerIntegrationTest;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class BalanceDriftIT extends LedgerIntegrationTest {

    @Autowired BalanceDriftJob job;
    @Autowired MeterRegistry meters;

    @Test
    void cleanAccountsReportNoDrift() {
        String acc = customer(750);
        assertThat(job.runOnce()).doesNotContain(acc);
    }

    @Test
    void tamperedCachedBalanceIsDetectedAndCounted() {
        String acc = customer(750);
        double before = meters.get("ledger.balance.drift").counter().count();

        jdbc.update("UPDATE accounts SET posted_balance = posted_balance + 5 WHERE account_id = ?", acc);

        assertThat(job.runOnce()).contains(acc);
        assertThat(meters.get("ledger.balance.drift").counter().count()).isGreaterThan(before);

        jdbc.update("UPDATE accounts SET posted_balance = posted_balance - 5 WHERE account_id = ?", acc);
        assertThat(job.runOnce()).doesNotContain(acc);
    }
}
