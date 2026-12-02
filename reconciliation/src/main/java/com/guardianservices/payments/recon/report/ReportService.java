package com.guardianservices.payments.recon.report;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.guardianservices.payments.common.audit.AuditService;
import com.guardianservices.payments.common.errors.ErrorCode;
import com.guardianservices.payments.common.errors.PaymentsException;
import com.guardianservices.payments.recon.report.dto.BreakDetail;
import com.guardianservices.payments.recon.report.dto.BreakResponse;
import com.guardianservices.payments.recon.report.dto.RunReport;
import com.guardianservices.payments.recon.report.dto.RunResponse;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** The report, the CSV export and the break lifecycle OPEN -> INVESTIGATING -> RESOLVED (ARCHITECTURE section 11). */
@Slf4j
@Service
public class ReportService {

    static final int MAX_BREAKS = 1000;

    private final RunRepository runs;
    private final BreakRepository breaks;
    private final CsvExporter csv;
    private final AuditService audit;
    private final ObjectMapper mapper;

    public ReportService(RunRepository runs, BreakRepository breaks, CsvExporter csv, AuditService audit,
                         ObjectMapper mapper) {
        this.runs = runs;
        this.breaks = breaks;
        this.csv = csv;
        this.audit = audit;
        this.mapper = mapper;
    }

    @Transactional(readOnly = true)
    public List<RunResponse> recent(int limit) {
        return runs.recent(Math.max(1, Math.min(limit, 100))).stream().map(RunResponse::of).toList();
    }

    @Transactional(readOnly = true)
    public RunReport report(LocalDate date) {
        RunRow run = runs.findByDate(date).orElseThrow(
                () -> new PaymentsException(ErrorCode.NOT_FOUND, "No reconciliation run for " + date));
        List<BreakRow> rows = breaks.forRun(run.runId(), MAX_BREAKS + 1);
        boolean truncated = rows.size() > MAX_BREAKS;
        List<BreakRow> shown = truncated ? rows.subList(0, MAX_BREAKS) : rows;
        Map<String, Integer> byType = new TreeMap<>();
        Map<String, Integer> byStatus = new TreeMap<>();
        int open = 0;
        for (BreakRow b : shown) {
            byType.merge(b.type(), 1, Integer::sum);
            byStatus.merge(b.status(), 1, Integer::sum);
            open += "RESOLVED".equals(b.status()) ? 0 : 1;
        }
        return new RunReport(RunResponse.of(run), new RunReport.Totals(run.matchedCount(), shown.size(), open,
                byType, byStatus, run.ledgerTotalMinor(), run.settlementTotalMinor(),
                run.ledgerTotalMinor() - run.settlementTotalMinor()),
                shown.stream().map(BreakResponse::of).toList(), truncated);
    }

    @Transactional(readOnly = true)
    public String csv(LocalDate date) {
        RunRow run = runs.findByDate(date).orElseThrow(
                () -> new PaymentsException(ErrorCode.NOT_FOUND, "No reconciliation run for " + date));
        return csv.toCsv(breaks.forRun(run.runId(), Integer.MAX_VALUE));
    }

    @Transactional(readOnly = true)
    public BreakDetail detail(UUID id) {
        BreakRow b = breaks.find(id).orElseThrow(() -> new PaymentsException(ErrorCode.NOT_FOUND, "Break not found"));
        return new BreakDetail(BreakResponse.of(b), breaks.events(id).stream()
                .map(e -> new BreakDetail.Event(e.fromStatus(), e.toStatus(), e.actor(), e.note(), e.at())).toList());
    }

    @Transactional
    public BreakResponse investigate(UUID id, String actor) {
        BreakRow b = lock(id);
        if (!"OPEN".equals(b.status())) {
            throw new PaymentsException(ErrorCode.INVALID_STATE, "Only an OPEN break can be put under investigation; "
                    + "this one is " + b.status());
        }
        breaks.setStatus(id, "INVESTIGATING", null, null);
        breaks.addEvent(id, "OPEN", "INVESTIGATING", actor, null);
        log.info("Break {} under investigation by {}", id, actor);
        BreakResponse updated = BreakResponse.of(breaks.find(id).orElseThrow());
        audit.record(actor, "BREAK_INVESTIGATING", "RECON_BREAK", id.toString(),
                mapper.valueToTree(BreakResponse.of(b)), mapper.valueToTree(updated));
        return updated;
    }

    @Transactional
    public BreakResponse resolve(UUID id, String resolution, String actor) {
        BreakRow b = lock(id);
        if ("RESOLVED".equals(b.status())) {
            throw new PaymentsException(ErrorCode.INVALID_STATE, "This break is already resolved");
        }
        breaks.setStatus(id, "RESOLVED", resolution, actor);
        breaks.addEvent(id, b.status(), "RESOLVED", actor, resolution);
        log.info("Break {} resolved by {}", id, actor);
        BreakResponse updated = BreakResponse.of(breaks.find(id).orElseThrow());
        audit.record(actor, "BREAK_RESOLVED", "RECON_BREAK", id.toString(),
                mapper.valueToTree(BreakResponse.of(b)), mapper.valueToTree(updated));
        return updated;
    }

    private BreakRow lock(UUID id) {
        return breaks.findForUpdate(id).orElseThrow(() -> new PaymentsException(ErrorCode.NOT_FOUND, "Break not found"));
    }
}
