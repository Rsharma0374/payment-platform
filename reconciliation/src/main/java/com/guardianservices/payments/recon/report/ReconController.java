package com.guardianservices.payments.recon.report;

import com.guardianservices.payments.common.errors.ErrorCode;
import com.guardianservices.payments.common.errors.PaymentsException;
import com.guardianservices.payments.recon.job.ReconRunService;
import com.guardianservices.payments.recon.report.dto.BreakDetail;
import com.guardianservices.payments.recon.report.dto.BreakResponse;
import com.guardianservices.payments.recon.report.dto.ResolveRequest;
import com.guardianservices.payments.recon.report.dto.RunReport;
import com.guardianservices.payments.recon.report.dto.RunRequest;
import com.guardianservices.payments.recon.report.dto.RunResponse;
import jakarta.validation.Valid;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Reconciliation is an OPS function end to end (SECURITY A3): running it, reading it and resolving breaks. */
@RestController
@RequestMapping("/api/v1/recon")
public class ReconController {

    private static final LocalDate EARLIEST = LocalDate.of(2000, 1, 1);

    private final ReconRunService runService;
    private final ReportService reports;

    public ReconController(ReconRunService runService, ReportService reports) {
        this.runService = runService;
        this.reports = reports;
    }

    /** Runs (or re-runs) a date now. Idempotent for the same inputs. */
    @PostMapping("/runs")
    @PreAuthorize("hasRole('OPS')")
    public RunResponse run(@Valid @RequestBody RunRequest request, Authentication caller) {
        LocalDate date = request.businessDate();
        if (date.isAfter(LocalDate.now(ZoneOffset.UTC)) || date.isBefore(EARLIEST)) {
            throw new PaymentsException(ErrorCode.VALIDATION_FAILED, "businessDate must be a past or current date");
        }
        return RunResponse.of(runService.run(date, caller.getName(), Boolean.TRUE.equals(request.acceptChangedFile())));
    }

    @GetMapping("/runs")
    @PreAuthorize("hasRole('OPS')")
    public List<RunResponse> recent(@RequestParam(defaultValue = "30") int limit) {
        return reports.recent(limit);
    }

    @GetMapping("/runs/{date}")
    @PreAuthorize("hasRole('OPS')")
    public RunReport report(@PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return reports.report(date);
    }

    @GetMapping(value = "/runs/{date}/breaks.csv", produces = "text/csv")
    @PreAuthorize("hasRole('OPS')")
    public ResponseEntity<String> csv(@PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        String body = reports.csv(date);
        return ResponseEntity.ok().contentType(new MediaType("text", "csv"))
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"recon-breaks-" + date + ".csv\"")
                .header("X-Content-Type-Options", "nosniff").body(body);
    }

    @GetMapping("/breaks/{id}")
    @PreAuthorize("hasRole('OPS')")
    public BreakDetail detail(@PathVariable UUID id) {
        return reports.detail(id);
    }

    @PostMapping("/breaks/{id}/investigate")
    @PreAuthorize("hasRole('OPS')")
    public BreakResponse investigate(@PathVariable UUID id, Authentication caller) {
        return reports.investigate(id, caller.getName());
    }

    @PostMapping("/breaks/{id}/resolve")
    @PreAuthorize("hasRole('OPS')")
    public BreakResponse resolve(@PathVariable UUID id, @Valid @RequestBody ResolveRequest request,
                                 Authentication caller) {
        return reports.resolve(id, request.resolution(), caller.getName());
    }
}
