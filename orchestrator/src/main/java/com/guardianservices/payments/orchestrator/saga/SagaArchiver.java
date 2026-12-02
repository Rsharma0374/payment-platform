package com.guardianservices.payments.orchestrator.saga;

import com.guardianservices.payments.orchestrator.config.OrchestratorProperties;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/** Nightly: moves COMPLETED / FAILED sagas (and their steps) older than the retention into the archive tables. */
@Slf4j
@Component
public class SagaArchiver {

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final OrchestratorProperties props;
    private final Counter archived;

    public SagaArchiver(JdbcClient jdbc, TransactionTemplate tx, OrchestratorProperties props, MeterRegistry meters) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.props = props;
        this.archived = meters.counter("saga.archived");
    }

    @Scheduled(cron = "${payments.orchestrator.archive-cron:0 30 2 * * *}")
    public void scheduled() {
        try {
            int n = archiveOlderThan(Instant.now().minus(props.archiveAfter()));
            if (n > 0) {
                log.info("Archived {} finished saga(s)", n);
            }
        } catch (RuntimeException e) {
            log.warn("Saga archive failed, will retry tomorrow: {}", e.toString());
        }
    }

    /** Archives in batches, one short transaction each, and returns how many sagas moved. */
    public int archiveOlderThan(Instant cutoff) {
        int total = 0;
        int moved;
        do {
            Integer batch = tx.execute(status -> moveBatch(cutoff));
            moved = batch == null ? 0 : batch;
            total += moved;
        } while (moved >= props.archiveBatch());
        archived.increment(total);
        return total;
    }

    private int moveBatch(Instant cutoff) {
        // SKIP LOCKED: never wait on, or race with, a saga some other transaction is touching
        java.util.List<java.util.UUID> ids = jdbc.sql("SELECT saga_id FROM sagas WHERE status IN ('COMPLETED', 'FAILED') "
                        + "AND updated_at < :cutoff ORDER BY updated_at LIMIT :n FOR UPDATE SKIP LOCKED")
                .param("cutoff", OffsetDateTime.ofInstant(cutoff, ZoneOffset.UTC)).param("n", props.archiveBatch())
                .query(java.util.UUID.class).list();
        if (ids.isEmpty()) {
            return 0;
        }
        jdbc.sql("INSERT INTO saga_steps_archive SELECT * FROM saga_steps WHERE saga_id IN (:ids)")
                .param("ids", ids).update();
        jdbc.sql("INSERT INTO saga_archive SELECT s.*, now() FROM sagas s WHERE s.saga_id IN (:ids)")
                .param("ids", ids).update();
        jdbc.sql("DELETE FROM saga_steps WHERE saga_id IN (:ids)").param("ids", ids).update();
        jdbc.sql("DELETE FROM sagas WHERE saga_id IN (:ids)").param("ids", ids).update();
        return ids.size();
    }
}
