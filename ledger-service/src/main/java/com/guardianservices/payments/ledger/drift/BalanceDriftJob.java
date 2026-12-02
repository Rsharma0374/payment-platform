package com.guardianservices.payments.ledger.drift;

import com.guardianservices.payments.ledger.journal.JournalRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Nightly invariant 3 check: cached balances vs SUM(postings). Exposes {@code ledger_balance_drift_total}. */
@Slf4j
@Component
public class BalanceDriftJob {

    private final JournalRepository journal;
    private final Counter drift;

    public BalanceDriftJob(JournalRepository journal, MeterRegistry meters) {
        this.journal = journal;
        this.drift = Counter.builder("ledger.balance.drift").description("Accounts whose balance != sum of postings")
                .register(meters);
    }

    @Scheduled(cron = "${payments.ledger.drift-cron:0 0 2 * * *}")
    public void scheduled() {
        runOnce();
    }

    /** @return ids of accounts whose cached balance differs from their postings */
    public List<String> runOnce() {
        List<String> drifted = journal.accountsWithBalanceDrift();
        if (!drifted.isEmpty()) {
            drift.increment(drifted.size());
            log.error("Ledger balance drift detected on {} account(s): {}", drifted.size(), drifted);
        } else {
            log.info("Ledger balance recompute: no drift");
        }
        return drifted;
    }
}
