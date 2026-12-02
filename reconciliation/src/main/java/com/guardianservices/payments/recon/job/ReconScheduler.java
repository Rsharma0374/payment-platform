package com.guardianservices.payments.recon.job;

import java.time.LocalDate;
import java.time.ZoneOffset;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** The end-of-day run ({@code payments.recon.cron}, default 23:30) for the current UTC business date. */
@Slf4j
@Component
public class ReconScheduler {

    private final ReconRunService service;

    public ReconScheduler(ReconRunService service) {
        this.service = service;
    }

    @Scheduled(cron = "${payments.recon.cron:0 30 23 * * *}", zone = "${payments.recon.zone:UTC}")
    public void endOfDay() {
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        try {
            service.run(today, "system:scheduler", false);
        } catch (RuntimeException e) {
            // already recorded on the run and in recon_runs_total{status="FAILED"}; the next day's run is unaffected
            log.error("Scheduled reconciliation for {} did not complete: {}", today, e.getMessage());
        }
    }
}
