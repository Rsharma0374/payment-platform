package com.guardianservices.payments.ledger.settlement.service;

import com.guardianservices.payments.common.errors.ErrorCode;
import com.guardianservices.payments.common.errors.PaymentsException;
import com.guardianservices.payments.ledger.journal.JournalRepository;
import com.guardianservices.payments.ledger.settlement.dto.SettlementPage;
import com.guardianservices.payments.ledger.settlement.dto.SettlementPosting;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Read-only view of the day's postings on SETTLEMENT accounts, for reconciliation (ARCHITECTURE section 11). */
@Slf4j
@Service
public class SettlementService {

    static final int MAX_LIMIT = 1000;
    private final JournalRepository journal;

    public SettlementService(JournalRepository journal) {
        this.journal = journal;
    }

    @Transactional(readOnly = true)
    public SettlementPage postings(LocalDate date, long afterId, int limit, String caller) {
        if (date == null) {
            throw new PaymentsException(ErrorCode.VALIDATION_FAILED, "date is required");
        }
        if (afterId < 0) {
            throw new PaymentsException(ErrorCode.VALIDATION_FAILED, "afterId must not be negative");
        }
        int capped = Math.max(1, Math.min(limit, MAX_LIMIT));
        // fetch one extra row to know whether another page exists
        List<SettlementPosting> rows = journal.settlementPostings(date.atStartOfDay().toInstant(ZoneOffset.UTC),
                date.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC), afterId, capped + 1);
        boolean more = rows.size() > capped;
        List<SettlementPosting> page = more ? rows.subList(0, capped) : rows;
        log.info("authz decision=ALLOW resource=settlement-postings:{} user={} rows={}", date, caller, page.size());
        return new SettlementPage(date, List.copyOf(page), more ? page.get(page.size() - 1).postingId() : null);
    }
}
