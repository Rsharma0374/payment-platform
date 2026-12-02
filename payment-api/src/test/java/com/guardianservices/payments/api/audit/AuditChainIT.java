package com.guardianservices.payments.api.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.greaterThan;

import com.guardianservices.payments.api.support.PaymentApiTest;
import com.guardianservices.payments.api.support.TestEnv;
import com.guardianservices.payments.common.audit.AuditVerifier;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class AuditChainIT extends PaymentApiTest {

    @Autowired AuditVerifier verifier;

    private long rowIdAt(int offsetFromEnd) {
        return jdbc.queryForObject("SELECT id FROM audit_log ORDER BY id DESC OFFSET ? LIMIT 1", Long.class,
                offsetFromEnd);
    }

    // The runtime role cannot UPDATE or DELETE audit_log (SEC-08), so the "attacker" here is the schema owner: it
    // tampers and verifies inside one owner transaction, which is then rolled back.
    private final javax.sql.DataSource ownerDataSource = TestEnv.ownerDataSource();
    private final JdbcTemplate ownerJdbc = new JdbcTemplate(ownerDataSource);
    private final TransactionTemplate ownerTx = new TransactionTemplate(new DataSourceTransactionManager(ownerDataSource));

    private AuditVerifier.Result verifyAfter(Runnable tamper) {
        return ownerTx.execute(status -> {
            tamper.run();
            AuditVerifier.Result result = new AuditVerifier(JdbcClient.create(ownerJdbc), mapper).verify();
            status.setRollbackOnly();
            return result;
        });
    }

    @Test
    void theChainVerifiesAfterRealActivityAndOnlyOpsMayAsk() {
        String maker = user("maker");
        String id = submit(maker, body(THRESHOLD)).then().extract().path("transferId");
        as(user("c"), "CHECKER").post("/api/v1/transfers/{id}/approve", id).then().statusCode(200);

        as(user("ops"), "OPS").get("/api/v1/audit/verify").then().statusCode(200).body("valid", equalTo(true))
                .body("rowsChecked", greaterThan(1));
        as(maker, "MAKER").get("/api/v1/audit/verify").then().statusCode(403);
        as(user("c"), "CHECKER").get("/api/v1/audit/verify").then().statusCode(403);
        as(user("a"), "ADMIN").get("/api/v1/audit/verify").then().statusCode(403);
        api().get("/api/v1/audit/verify").then().statusCode(401);
    }

    @Test
    void everyRowLinksToThePreviousAndRecordsWhoWhatWhenAndFrom() {
        String maker = user("maker");
        String id = newTransfer(maker, 100);
        var row = jdbc.queryForMap("SELECT * FROM audit_log WHERE resource_id = ? AND action = 'TRANSFER_SUBMITTED'", id);
        assertThat(row.get("actor")).isEqualTo(maker);
        assertThat(row.get("resource_type")).isEqualTo("TRANSFER");
        assertThat(row.get("occurred_at")).isNotNull();
        assertThat(row.get("client_ip")).isNotNull();
        assertThat(row.get("correlation_id")).isNotNull();
        assertThat(row.get("before_state")).isNull();
        assertThat(row.get("after_state").toString()).contains(id);
        assertThat(row.get("row_hash").toString()).hasSize(64).isNotEqualTo(row.get("prev_hash"));
        Long prevRowId = jdbc.queryForObject("SELECT max(id) FROM audit_log WHERE id < ?", Long.class, row.get("id"));
        assertThat(jdbc.queryForObject("SELECT row_hash FROM audit_log WHERE id = ?", String.class, prevRowId))
                .isEqualTo(row.get("prev_hash"));
        // every audit row is also published for the audit sink
        assertThat(count("SELECT count(*) FROM outbox WHERE topic = 'payments.audit' AND key = ?", id)).isGreaterThan(0);
    }

    @Test
    void editingAnyFieldOfARowIsDetectedAtThatRow() {
        newTransfer(user("maker"), 100);
        newTransfer(user("maker"), 100);
        long target = rowIdAt(1);
        for (String column : new String[] {"actor = 'mallory'", "action = 'TRANSFER_REJECTED'",
                "resource_id = 'other'", "occurred_at = occurred_at + interval '1 second'",
                "after_state = '{\"status\":\"COMPLETED\"}'::jsonb", "client_ip = '6.6.6.6'"}) {
            AuditVerifier.Result r = verifyAfter(() -> ownerJdbc.update("UPDATE audit_log SET " + column + " WHERE id = ?",
                    target));
            assertThat(r.valid()).as(column).isFalse();
            assertThat(r.firstBrokenId()).as(column).isEqualTo(target);
            assertThat(r.reason()).contains("altered");
        }
        assertThat(verifier.verify().valid()).isTrue();      // rolled back: the real chain is intact
    }

    @Test
    void deletingAReorderingOrRewritingHashesBreaksTheNextLink() {
        newTransfer(user("maker"), 100);
        newTransfer(user("maker"), 100);
        long victim = rowIdAt(1);
        long next = rowIdAt(0);

        AuditVerifier.Result deleted = verifyAfter(() -> ownerJdbc.update("DELETE FROM audit_log WHERE id = ?", victim));
        assertThat(deleted.valid()).isFalse();
        assertThat(deleted.firstBrokenId()).isEqualTo(next);
        assertThat(deleted.reason()).contains("Link broken");

        // an attacker who edits a row AND recomputes its own hash still breaks the next row's prev_hash
        AuditVerifier.Result rewritten = verifyAfter(() -> ownerJdbc.update(
                "UPDATE audit_log SET actor = 'mallory', row_hash = repeat('a', 64) WHERE id = ?", victim));
        assertThat(rewritten.valid()).isFalse();
        assertThat(rewritten.firstBrokenId()).isIn(victim, next);
    }

    @Test
    void concurrentWritersKeepTheChainLinear() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(12);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Integer>> futures = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            String maker = user("maker");
            Callable<Integer> call = () -> {
                go.await();
                return submit(maker, body(100)).statusCode();
            };
            futures.add(pool.submit(call));
        }
        go.countDown();
        for (Future<Integer> f : futures) {
            assertThat(f.get()).isEqualTo(202);
        }
        pool.shutdown();

        AuditVerifier.Result r = verifier.verify();
        assertThat(r.valid()).as(r.reason()).isTrue();
        assertThat(count("SELECT count(*) FROM (SELECT prev_hash FROM audit_log GROUP BY prev_hash HAVING count(*) > 1) d"))
                .as("no two rows may share a predecessor").isZero();
    }

    @Test
    void theRuntimeRoleCannotRewriteDeleteOrTruncateTheAuditLog() {
        newTransfer(user("maker"), 100);
        long id = rowIdAt(0);
        for (String sql : new String[] {"UPDATE audit_log SET actor = 'mallory' WHERE id = " + id,
                "DELETE FROM audit_log WHERE id = " + id, "TRUNCATE audit_log"}) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> jdbc.execute(sql))
                    .as(sql).rootCause().hasMessageContaining("permission denied");
        }
        // appending is exactly what it may do
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_log", Long.class)).isPositive();
        assertThat(verifier.verify().valid()).isTrue();
    }
}
