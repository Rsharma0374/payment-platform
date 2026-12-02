package com.guardianservices.payments.orchestrator.saga;

import static org.assertj.core.api.Assertions.assertThat;

import com.guardianservices.payments.orchestrator.support.SagaIntegrationTest;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class SagaArchiveIT extends SagaIntegrationTest {

    @Autowired SagaArchiver archiver;

    private UUID sagaOf(String transferId) {
        return jdbc.queryForObject("SELECT saga_id FROM sagas WHERE transfer_id = ?::uuid", UUID.class, transferId);
    }

    private String sagaWith(String status, int ageDays) {
        String id = start();
        jdbc.update("UPDATE sagas SET status = ?, updated_at = now() - make_interval(days => ?) WHERE transfer_id = ?::uuid",
                status, ageDays, id);
        return id;
    }

    private int count(String table, UUID sagaId) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE saga_id = ?", Integer.class, sagaId);
    }

    @Test
    void movesOnlyOldFinishedSagasWithTheirStepsAndNeverTouchesTheRest() {
        String oldDone = sagaWith("COMPLETED", 120);
        String oldFailed = sagaWith("FAILED", 100);
        String recentDone = sagaWith("COMPLETED", 10);
        String oldStuck = sagaWith("COMPENSATION_FAILED", 400);   // needs an operator: never archived
        String oldActive = sagaWith("RUNNING", 400);              // still in flight
        List<UUID> moved = List.of(sagaOf(oldDone), sagaOf(oldFailed));
        int stepsBefore = count("saga_steps", moved.get(0));
        assertThat(stepsBefore).isPositive();

        archiver.archiveOlderThan(Instant.now().minus(Duration.ofDays(90)));

        for (UUID id : moved) {
            assertThat(count("sagas", id)).isZero();
            assertThat(count("saga_steps", id)).isZero();
            assertThat(count("saga_archive", id)).isEqualTo(1);
        }
        assertThat(count("saga_steps_archive", moved.get(0))).isEqualTo(stepsBefore);
        for (String kept : List.of(recentDone, oldStuck, oldActive)) {
            assertThat(count("sagas", sagaOf(kept))).isEqualTo(1);
            assertThat(count("saga_archive", sagaOf(kept))).isZero();
        }
        assertThat(jdbc.queryForObject("SELECT archived_at IS NOT NULL FROM saga_archive WHERE saga_id = ?",
                Boolean.class, moved.get(0))).isTrue();
    }

    @Test
    void isIdempotentAndWorksAcrossBatches() {
        for (int i = 0; i < 3; i++) {
            sagaWith("COMPLETED", 200);
        }
        Instant cutoff = Instant.now().minus(Duration.ofDays(90));
        int first = archiver.archiveOlderThan(cutoff);
        assertThat(first).isGreaterThanOrEqualTo(3);
        assertThat(archiver.archiveOlderThan(cutoff)).isZero();
    }
}
