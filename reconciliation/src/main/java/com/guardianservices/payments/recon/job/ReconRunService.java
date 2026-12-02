package com.guardianservices.payments.recon.job;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.guardianservices.payments.common.audit.AuditService;
import com.guardianservices.payments.common.errors.ErrorCode;
import com.guardianservices.payments.common.errors.PaymentsException;
import com.guardianservices.payments.common.ids.Ids;
import com.guardianservices.payments.recon.ledger.LedgerClient;
import com.guardianservices.payments.recon.ledger.LedgerUnavailableException;
import com.guardianservices.payments.recon.matching.Break;
import com.guardianservices.payments.recon.matching.LedgerPosting;
import com.guardianservices.payments.recon.matching.MatchResult;
import com.guardianservices.payments.recon.matching.Matcher;
import com.guardianservices.payments.recon.matching.SettlementRow;
import com.guardianservices.payments.recon.report.BreakRepository;
import com.guardianservices.payments.recon.report.BreakRow;
import com.guardianservices.payments.recon.report.ReconMetrics;
import com.guardianservices.payments.recon.report.RunRepository;
import com.guardianservices.payments.recon.report.RunRow;
import com.guardianservices.payments.recon.source.SettlementCsvParser;
import com.guardianservices.payments.recon.source.SettlementFile;
import com.guardianservices.payments.recon.source.SettlementInputException;
import com.guardianservices.payments.recon.source.SettlementSource;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * One reconciliation run for a business date (ARCHITECTURE section 11).
 *
 * <p>The slow work (reading the file, paging the ledger) happens outside any database transaction; the run is marked
 * RUNNING in a short transaction first and its results are written in one transaction last. Re-running a date is
 * idempotent: the run row is reused, a break that still stands keeps its status and resolution, a break that no
 * longer applies is auto-resolved, and a failed re-run leaves the earlier completed result untouched.
 */
@Slf4j
@Service
public class ReconRunService {

    static final String SYSTEM = "system:recon";
    /** A RUNNING row older than this is a crashed run and may be taken over. */
    static final Duration STALE_RUN = Duration.ofMinutes(15);

    private record Started(UUID runId, RunRow prior) {
    }

    private final RunRepository runs;
    private final BreakRepository breaks;
    private final SettlementSource source;
    private final SettlementCsvParser parser;
    private final LedgerClient ledger;
    private final Matcher matcher;
    private final TransactionTemplate tx;
    private final ReconMetrics metrics;
    private final AuditService audit;
    private final ObjectMapper mapper;

    public ReconRunService(RunRepository runs, BreakRepository breaks, SettlementSource source,
                           SettlementCsvParser parser, LedgerClient ledger, Matcher matcher, TransactionTemplate tx,
                           ReconMetrics metrics, AuditService audit, ObjectMapper mapper) {
        this.runs = runs;
        this.breaks = breaks;
        this.source = source;
        this.parser = parser;
        this.ledger = ledger;
        this.matcher = matcher;
        this.tx = tx;
        this.metrics = metrics;
        this.audit = audit;
        this.mapper = mapper;
    }

    /**
     * @throws PaymentsException {@code REQUEST_IN_PROGRESS} if the date is already being reconciled;
     *                           {@code RECON_FAILED} if an input is missing, invalid or unreachable
     */
    public RunRow run(LocalDate date, String triggeredBy, boolean acceptChangedFile) {
        Started started = java.util.Objects.requireNonNull(tx.execute(status -> begin(date, triggeredBy)),
                "the run could not be started");
        UUID runId = started.runId();
        RunRow prior = started.prior();
        try {
            SettlementFile file = source.load(date).orElseThrow(
                    () -> new SettlementInputException("There is no settlement file for " + date));
            boolean changed = prior != null && "COMPLETED".equals(prior.status()) && prior.settlementChecksum() != null
                    && !prior.settlementChecksum().equals(file.sha256());
            if (changed && !acceptChangedFile) {
                throw new SettlementInputException("The settlement file for " + date + " changed since it was "
                        + "reconciled (checksum " + prior.settlementChecksum().substring(0, 12) + "... -> "
                        + file.sha256().substring(0, 12) + "...); a replaced or tampered file is not accepted "
                        + "unless the run is explicitly told to accept a changed file");
            }
            List<SettlementRow> rows = parser.parse(file.content());
            List<LedgerPosting> postings = ledger.settlementPostings(date);
            MatchResult result = matcher.match(postings, rows);
            tx.executeWithoutResult(status -> persist(runId, result, file.sha256(), changed, triggeredBy));
            metrics.runFinished("COMPLETED");
            log.info("Reconciliation {} done: {} matched, {} break(s)", date, result.matched(), result.breaks().size());
        } catch (SettlementInputException | LedgerUnavailableException e) {
            failed(runId, prior, e.getMessage());
            throw new PaymentsException(ErrorCode.RECON_FAILED, e.getMessage());
        } catch (RuntimeException e) {
            log.error("Reconciliation {} failed unexpectedly", date, e);
            failed(runId, prior, "Unexpected error while reconciling");
            throw new PaymentsException(ErrorCode.RECON_FAILED, "Unexpected error while reconciling");
        }
        return runs.findById(runId).orElseThrow();
    }

    private Started begin(LocalDate date, String by) {
        RunRow prior = runs.findByDateForUpdate(date).orElse(null);
        if (prior == null) {
            UUID id = Ids.newId();
            try {
                runs.insertRunning(id, date, by);
            } catch (DuplicateKeyException e) {
                throw new PaymentsException(ErrorCode.REQUEST_IN_PROGRESS, "Another run for " + date + " just started");
            }
            audit.record(by, "RECON_RUN_REQUESTED", "RECON_RUN", id.toString(), null,
                    mapper.createObjectNode().put("businessDate", date.toString()));
            return new Started(id, null);
        }
        if ("RUNNING".equals(prior.status()) && prior.startedAt().isAfter(Instant.now().minus(STALE_RUN))) {
            throw new PaymentsException(ErrorCode.REQUEST_IN_PROGRESS, "A run for " + date + " is already in progress");
        }
        runs.markRunning(prior.runId(), by);
        audit.record(by, "RECON_RUN_REQUESTED", "RECON_RUN", prior.runId().toString(), null,
                mapper.createObjectNode()
                        .put("businessDate", date.toString()).put("rerun", true));
        return new Started(prior.runId(), prior);
    }

    private void failed(UUID runId, RunRow prior, String reason) {
        String text = reason.length() > 500 ? reason.substring(0, 500) : reason;
        tx.executeWithoutResult(status -> {
            if (prior != null && "COMPLETED".equals(prior.status())) {
                runs.restore(prior, "Last re-run failed: " + text);        // the earlier result still stands
            } else {
                runs.fail(runId, text);
            }
            metrics.runFinished("FAILED");
        });
    }

    private void persist(UUID runId, MatchResult result, String checksum, boolean acceptedChange, String actor) {
        Map<String, BreakRow> existing = new HashMap<>();
        breaks.forRun(runId, Integer.MAX_VALUE).forEach(b -> existing.put(b.endToEndId() + "|" + b.type(), b));
        Set<String> seen = new HashSet<>();
        for (Break b : result.breaks()) {
            String key = b.endToEndId() + "|" + b.type().name();
            seen.add(key);
            BreakRow ex = existing.get(key);
            if (ex == null) {
                UUID id = Ids.newId();
                breaks.insert(id, runId, b);
                breaks.addEvent(id, null, "OPEN", SYSTEM, "Detected: " + b.detail());
                metrics.breakDetected(b.type());
                continue;
            }
            breaks.refresh(ex.breakId(), b);
            if ("RESOLVED".equals(ex.status()) && SYSTEM.equals(ex.resolvedBy())) {
                breaks.setStatus(ex.breakId(), "OPEN", null, null);        // it was auto-resolved but is back
                breaks.addEvent(ex.breakId(), "RESOLVED", "OPEN", SYSTEM, "Reappeared when the date was re-run");
            }
            // a break a person resolved stays resolved: that was their decision
        }
        existing.forEach((key, ex) -> {
            if (!seen.contains(key) && !"RESOLVED".equals(ex.status())) {
                breaks.setStatus(ex.breakId(), "RESOLVED", "Auto-resolved: no longer present when the date was re-run",
                        SYSTEM);
                breaks.addEvent(ex.breakId(), ex.status(), "RESOLVED", SYSTEM, "No longer present at re-run");
            }
        });
        runs.complete(runId, result.ledgerCount(), result.settlementCount(), result.matched(), result.breaks().size(),
                result.ignoredCount(), result.ledgerTotalMinor(), result.settlementTotalMinor(), checksum,
                acceptedChange);
        if (acceptedChange) {
            // replacing an already-reconciled settlement file is a deliberate override: leave a tamper-evident record
            audit.record(actor, "RECON_CHANGED_FILE_ACCEPTED", "RECON_RUN", runId.toString(), null,
                    mapper.createObjectNode()
                            .put("settlementChecksum", checksum).put("breaks", result.breaks().size()));
        }
    }
}
