package com.guardianservices.payments.ledger.commands;

import com.guardianservices.payments.common.events.EventEnvelope;
import com.guardianservices.payments.ledger.account.OptimisticConflictException;
import com.guardianservices.payments.ledger.config.LedgerProperties;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * Retry wrapper around the transactional handler: optimistic conflicts are retried (new transaction each
 * time) with jitter, up to {@code maxAttempts}, then the command is rejected cleanly (ARCHITECTURE 6.3).
 */
@Slf4j
@Component
public class LedgerCommandProcessor {

    private final LedgerCommandService service;
    private final int maxAttempts;

    public LedgerCommandProcessor(LedgerCommandService service, LedgerProperties props) {
        this.service = service;
        this.maxAttempts = props.maxAttempts();
    }

    public void process(EventEnvelope cmd) {
        for (int attempt = 1; ; attempt++) {
            try {
                service.handle(cmd);
                return;
            } catch (OptimisticConflictException e) {
                if (attempt >= maxAttempts) {
                    service.rejectAfterContention(cmd);
                    return;
                }
                long jitterMs = ThreadLocalRandom.current().nextLong(5, 25L * attempt + 5);
                log.debug("Optimistic conflict on {} (attempt {}), retrying in {} ms", cmd.type(), attempt, jitterMs);
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(jitterMs));
            }
        }
    }
}
