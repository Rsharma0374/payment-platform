package com.guardianservices.payments.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;

import com.guardianservices.payments.api.support.PaymentApiTest;
import com.zaxxer.hikari.HikariDataSource;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.restassured.response.Response;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;

/** ARCHITECTURE section 14: bulkhead per controller, a 2 s budget on repository calls, shed load instead of hanging. */
@Import(com.guardianservices.testsupport.SlowEndpoint.class)
class ResilienceIT extends PaymentApiTest {

    @Autowired BulkheadRegistry bulkheads;
    @Autowired DataSource dataSource;

    private List<Boolean> exhaust(Bulkhead b) {
        List<Boolean> acquired = new ArrayList<>();
        for (int i = 0; i < b.getBulkheadConfig().getMaxConcurrentCalls(); i++) {
            acquired.add(b.tryAcquirePermission());
        }
        return acquired;
    }

    private void release(Bulkhead b, int permits) {
        for (int i = 0; i < permits; i++) {
            b.onComplete();
        }
    }

    // ---------------------------------------------------------------- bulkheads

    @Test
    void aFullWriteBulkheadShedsLoadWith503AndRetryAfterAndCreatesNothing() {
        Bulkhead write = bulkheads.bulkhead("transfers-write");
        String maker = user("maker");
        int before = count("SELECT count(*) FROM transfers WHERE maker_user_id = ?", maker);
        assertThat(exhaust(write)).doesNotContain(false);
        try {
            Response res = submit(maker, body(100));
            res.then().statusCode(503).header("Retry-After", "1").body("code", equalTo("OVERLOADED"));
            assertThat(res.asString()).doesNotContain("Bulkhead").doesNotContain("resilience4j");   // no internals
            assertThat(count("SELECT count(*) FROM transfers WHERE maker_user_id = ?", maker)).isEqualTo(before);
            assertThat(count("SELECT count(*) FROM idempotency_keys WHERE user_id = ?", maker)).isZero();
        } finally {
            release(write, write.getBulkheadConfig().getMaxConcurrentCalls());
        }
        // capacity returns the moment the permits do
        submit(maker, body(100)).then().statusCode(202);
        assertThat(write.getMetrics().getAvailableConcurrentCalls())
                .isEqualTo(write.getBulkheadConfig().getMaxConcurrentCalls());
    }

    @Test
    void eachControllerHasItsOwnBulkheadSoOneBusyAreaDoesNotStarveTheOthers() {
        Bulkhead write = bulkheads.bulkhead("transfers-write");
        String maker = user("maker");
        String id = newTransfer(maker, 100);
        assertThat(exhaust(write)).doesNotContain(false);
        try {
            submit(maker, body(100)).then().statusCode(503);                                     // writes are shed...
            as(maker, "MAKER").get("/api/v1/transfers/{id}", id).then().statusCode(200);        // ...reads still work
            as(maker, "MAKER").get("/api/v1/transfers").then().statusCode(200);
            as(user("c"), "CHECKER").post("/api/v1/transfers/{id}/approve", UUID.randomUUID()).then().statusCode(404);
        } finally {
            release(write, write.getBulkheadConfig().getMaxConcurrentCalls());
        }
    }

    @Test
    void theReadAndApprovalBulkheadsShedLoadToo() {
        for (String name : new String[] {"transfers-read", "approvals"}) {
            Bulkhead b = bulkheads.bulkhead(name);
            assertThat(exhaust(b)).as(name).doesNotContain(false);
            try {
                Response res = "approvals".equals(name)
                        ? as(user("c"), "CHECKER").post("/api/v1/transfers/{id}/approve", UUID.randomUUID())
                        : as(user("m"), "MAKER").get("/api/v1/transfers");
                res.then().statusCode(503).header("Retry-After", "1").body("code", equalTo("OVERLOADED"));
            } finally {
                release(b, b.getBulkheadConfig().getMaxConcurrentCalls());
            }
        }
    }

    // ---------------------------------------------------------------- the 2 s repository budget

    @Test
    void aStatementRunningPastTwoSecondsIsCancelledAndAnswered503() {
        long start = System.nanoTime();
        Response res = as(user("ops"), "OPS").get("/test/slow");
        long millis = (System.nanoTime() - start) / 1_000_000;

        res.then().statusCode(503).header("Retry-After", "1").body("code", equalTo("SERVICE_UNAVAILABLE"));
        assertThat(millis).as("answered at the 2 s budget, not after the 5 s statement").isBetween(1_800L, 4_000L);
        assertThat(res.asString()).doesNotContain("pg_sleep").doesNotContain("PSQL").doesNotContain("SQL");
    }

    @Test
    void anExhaustedConnectionPoolFailsFastWith503AndRecoversWhenConnectionsReturn() throws SQLException {
        int size = ((HikariDataSource) dataSource).getMaximumPoolSize();
        List<Connection> held = new ArrayList<>();
        String maker = user("maker");
        try {
            for (int i = 0; i < size; i++) {
                held.add(dataSource.getConnection());
            }
            long start = System.nanoTime();
            Response res = as(maker, "MAKER").get("/api/v1/transfers");
            long millis = (System.nanoTime() - start) / 1_000_000;
            res.then().statusCode(503).header("Retry-After", "1").body("code", equalTo("SERVICE_UNAVAILABLE"));
            assertThat(millis).as("fails at the 2 s connection timeout, not the 30 s default").isLessThan(4_000L);
        } finally {
            for (Connection c : held) {
                c.close();
            }
        }
        as(maker, "MAKER").get("/api/v1/transfers").then().statusCode(200);
    }
}
