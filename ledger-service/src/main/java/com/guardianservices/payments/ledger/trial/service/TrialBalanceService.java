package com.guardianservices.payments.ledger.trial.service;

import com.guardianservices.payments.ledger.trial.dto.TrialBalanceResponse;
import com.guardianservices.payments.ledger.trial.dto.TrialBalanceResponse.CurrencyTotals;
import com.guardianservices.payments.ledger.trial.repository.TrialBalanceRepository;
import com.guardianservices.payments.ledger.config.LedgerProperties;
import com.guardianservices.payments.ledger.journal.JournalRepository;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** Read-only check of the ledger invariants, used by OPS and by the load test's before/after comparison. */
@Service
public class TrialBalanceService {

    private static final long[] ZERO = {0, 0, 0, 0};

    private final TrialBalanceRepository repository;
    private final JournalRepository journal;
    private final LedgerProperties props;

    public TrialBalanceService(TrialBalanceRepository repository, JournalRepository journal, LedgerProperties props) {
        this.repository = repository;
        this.journal = journal;
        this.props = props;
    }

    /** One snapshot: REPEATABLE READ so concurrent postings cannot make the totals disagree with each other. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public TrialBalanceResponse trialBalance() {
        Map<String, long[]> accounts = repository.accountTotals();
        Map<String, long[]> postings = repository.postingTotals();
        Map<String, long[]> holds = repository.activeHoldTotals();
        List<String> drift = journal.accountsWithBalanceDrift();

        List<CurrencyTotals> currencies = new TreeSet<>(accounts.keySet()).stream().map(ccy -> {
            long[] a = accounts.getOrDefault(ccy, ZERO);
            long[] p = postings.getOrDefault(ccy, ZERO);
            long active = holds.getOrDefault(ccy, ZERO)[0];
            String inFlight = props.inFlightAccount(ccy);
            boolean ok = p[0] == p[1] && a[1] == 0 && a[3] == active;
            return new CurrencyTotals(ccy, a[0], a[1], a[2], a[3], active, p[0], p[1],
                    inFlight == null ? 0 : repository.postedBalance(inFlight), ok);
        }).toList();
        boolean balanced = drift.isEmpty() && currencies.stream().allMatch(CurrencyTotals::balanced);
        return new TrialBalanceResponse(Instant.now(), balanced, currencies, drift);
    }
}
