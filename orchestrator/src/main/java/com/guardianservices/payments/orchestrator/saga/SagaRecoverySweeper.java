package com.guardianservices.payments.orchestrator.saga;

import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Every 30 s re-issues the last command of any saga with no reply for 60 s (ARCHITECTURE section 5.2). This is
 * what makes a crashed orchestrator, a lost reply or a ledger outage converge without manual intervention.
 */
@Slf4j
@Component
public class SagaRecoverySweeper {

    private final SagaService service;

    public SagaRecoverySweeper(SagaService service) {
        this.service = service;
    }

    @Scheduled(fixedDelayString = "${payments.orchestrator.sweep-interval:30s}")
    public void sweep() {
        try {
            int resent = service.resendStuck();
            if (resent > 0) {
                log.info("Recovery sweep re-issued {} command(s)", resent);
            }
        } catch (RuntimeException e) {
            log.warn("Recovery sweep failed, will retry: {}", e.toString());
        }
    }
}
