package com.guardianservices.payments.api.idempotency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;

import com.guardianservices.payments.api.support.PaymentApiTest;
import io.restassured.response.Response;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** ARCHITECTURE section 8, row by row. */
class IdempotencyIT extends PaymentApiTest {

    @Autowired IdempotencyService idempotency;

    private int transfersOf(String maker) {
        return count("SELECT count(*) FROM transfers WHERE maker_user_id = ?", maker);
    }

    @Test
    void sameKeyAndSameBodyReplaysTheOriginalResponse() {
        String maker = user("maker");
        String key = UUID.randomUUID().toString();
        Map<String, Object> b = body(250_000);

        Response first = submit(maker, key, b);
        Response second = submit(maker, key, b);
        Response third = submit(maker, key, b);

        first.then().statusCode(202);
        assertThat(first.header("Idempotent-Replay")).isNull();
        for (Response replay : List.of(second, third)) {
            replay.then().statusCode(202).header("Idempotent-Replay", "true");
            assertThat(replay.asString()).isEqualTo(first.asString());      // byte-for-byte
            assertThat(replay.header("Location")).isEqualTo(first.header("Location"));
        }
        assertThat(transfersOf(maker)).isEqualTo(1);
        assertThat(events(first.path("transferId"))).hasSize(1);             // one event, not three
    }

    @Test
    void sameKeyWithADifferentBodyIsRejectedWith422AndChangesNothing() {
        String maker = user("maker");
        String key = UUID.randomUUID().toString();
        Map<String, Object> original = body("E2E-ORIG", 100);
        submit(maker, key, original).then().statusCode(202);

        Map<String, Object> changedAmount = new LinkedHashMap<>(original);
        changedAmount.put("instructedAmount", Map.of("minorUnits", 101, "currency", "INR"));
        submit(maker, key, changedAmount).then().statusCode(422).body("code", equalTo("IDEMPOTENCY_KEY_REUSED"));

        Map<String, Object> changedRef = new LinkedHashMap<>(original);
        changedRef.put("endToEndId", "E2E-OTHER");
        submit(maker, key, changedRef).then().statusCode(422).body("code", equalTo("IDEMPOTENCY_KEY_REUSED"));

        Map<String, Object> changedRemittance = new LinkedHashMap<>(original);
        changedRemittance.remove("remittanceInfo");
        submit(maker, key, changedRemittance).then().statusCode(422);

        assertThat(transfersOf(maker)).isEqualTo(1);
        // the original is still replayable afterwards
        submit(maker, key, original).then().statusCode(202).header("Idempotent-Replay", "true");
    }

    @Test
    void fieldOrderAndWhitespaceDoNotChangeTheRequestHash() {
        String maker = user("maker");
        String key = UUID.randomUUID().toString();
        String first = "{\"endToEndId\":\"E2E-ORDER\",\"debtorAccount\":\"ACC-1001\",\"creditorAccount\":\"ACC-1002\","
                + "\"instructedAmount\":{\"minorUnits\":500,\"currency\":\"INR\"},\"remittanceInfo\":\"x\"}";
        String reordered = "{ \"remittanceInfo\" : \"x\",\n \"instructedAmount\": {\"currency\":\"INR\","
                + "\"minorUnits\":500}, \"creditorAccount\":\"ACC-1002\", \"debtorAccount\":\"ACC-1001\", "
                + "\"endToEndId\":\"E2E-ORDER\" }";
        Response a = as(maker, "MAKER").header("Idempotency-Key", key).body(first).post("/api/v1/transfers");
        Response b = as(maker, "MAKER").header("Idempotency-Key", key).body(reordered).post("/api/v1/transfers");
        a.then().statusCode(202);
        b.then().statusCode(202).header("Idempotent-Replay", "true");
        assertThat(b.asString()).isEqualTo(a.asString());
    }

    @Test
    void keysAreScopedToTheAuthenticatedUser() {
        String key = UUID.randomUUID().toString();
        String alice = user("alice");
        String bob = user("bob");
        String a = submit(alice, key, body(100)).then().statusCode(202).extract().path("transferId");
        Response forBob = submit(bob, key, body(100));
        forBob.then().statusCode(202);
        assertThat(forBob.header("Idempotent-Replay")).isNull();
        assertThat((String) forBob.path("transferId")).isNotEqualTo(a);
        assertThat(count("SELECT count(*) FROM idempotency_keys WHERE key = ?", key)).isEqualTo(2);
    }

    @Test
    void aStoredRowWithNoResponseYetMeans409RequestInProgress() {
        String maker = user("maker");
        String key = UUID.randomUUID().toString();
        Map<String, Object> b = body(100);
        submit(maker, key, b).then().statusCode(202);
        // simulate the first request still running: row exists but has no response, and Redis has no copy
        jdbc.update("UPDATE idempotency_keys SET response_status = NULL, response_body = NULL "
                + "WHERE key = ? AND user_id = ?", key, maker);
        redis.delete(redis.keys("idem:*:" + maker + ":*"));

        submit(maker, key, b).then().statusCode(409).body("code", equalTo("REQUEST_IN_PROGRESS"));
    }

    @Test
    void concurrentIdenticalRequestsCreateExactlyOneTransfer() throws Exception {
        String maker = user("maker");
        String key = UUID.randomUUID().toString();
        Map<String, Object> b = body(300_000);

        List<Response> responses = parallel(20, () -> submit(maker, key, b));

        assertThat(responses).allSatisfy(r -> assertThat(r.statusCode()).isEqualTo(202));
        Set<String> ids = responses.stream().map(r -> (String) r.path("transferId")).collect(Collectors.toSet());
        assertThat(ids).hasSize(1);
        assertThat(responses.stream().filter(r -> r.header("Idempotent-Replay") == null)).hasSize(1);
        assertThat(transfersOf(maker)).isEqualTo(1);
        assertThat(events(ids.iterator().next())).hasSize(1);
    }

    @Test
    void concurrentRequestsReusingOneKeyForDifferentBodiesLetExactlyOneWin() throws Exception {
        String maker = user("maker");
        String key = UUID.randomUUID().toString();
        List<Callable<Response>> calls = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            Map<String, Object> b = body("E2E-RACE-" + i, 100 + i);
            calls.add(() -> submit(maker, key, b));
        }

        List<Response> responses = parallelCalls(calls);

        assertThat(responses.stream().filter(r -> r.statusCode() == 202)).hasSize(1);
        assertThat(responses.stream().filter(r -> r.statusCode() == 422)).hasSize(9);
        assertThat(transfersOf(maker)).isEqualTo(1);
    }

    @Test
    void redisIsAcceleratorOnlyPostgresRemainsTheSourceOfTruth() {
        String maker = user("maker");
        String key = UUID.randomUUID().toString();
        Map<String, Object> b = body(100);
        Response first = submit(maker, key, b);

        Set<String> cached = redis.keys("idem:payments:" + maker + ":" + key);
        assertThat(cached).hasSize(1);
        assertThat(redis.getExpire(cached.iterator().next())).isBetween(86_000L, 86_400L);   // 24 h TTL

        redis.delete(cached);                                               // cache lost
        Response replay = submit(maker, key, b);
        replay.then().statusCode(202).header("Idempotent-Replay", "true");
        assertThat(replay.asString()).isEqualTo(first.asString());
        assertThat(redis.keys("idem:payments:" + maker + ":" + key)).hasSize(1);   // repopulated
        // a cache hit with a different body is still a 422
        submit(maker, key, body(999)).then().statusCode(422);
    }

    @Test
    void keysExpireAfterTheTtlAndAreNotKeptForRolledBackRequests() {
        String maker = user("maker");
        String key = UUID.randomUUID().toString();
        submit(maker, key, body(100)).then().statusCode(202);
        jdbc.update("UPDATE idempotency_keys SET created_at = now() - interval '25 hours' WHERE key = ? AND user_id = ?",
                key, maker);
        assertThat(idempotency.purgeExpired()).isGreaterThanOrEqualTo(1);
        assertThat(count("SELECT count(*) FROM idempotency_keys WHERE key = ?", key)).isZero();

        // a request that fails after claiming the key (duplicate endToEndId) must not leave the key behind
        Map<String, Object> dup = body("E2E-ROLLBACK-" + UUID.randomUUID().toString().substring(0, 6), 100);
        submit(maker, dup).then().statusCode(202);
        String key2 = UUID.randomUUID().toString();
        submit(maker, key2, dup).then().statusCode(409);
        assertThat(count("SELECT count(*) FROM idempotency_keys WHERE key = ?", key2)).isZero();
    }

    // ---------------------------------------------------------------------------------------------

    private List<Response> parallel(int n, Callable<Response> call) throws Exception {
        List<Callable<Response>> calls = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            calls.add(call);
        }
        return parallelCalls(calls);
    }

    private List<Response> parallelCalls(List<Callable<Response>> calls) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(calls.size());
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Response>> futures = new ArrayList<>();
        for (Callable<Response> c : calls) {
            futures.add(pool.submit(() -> {
                go.await();
                return c.call();
            }));
        }
        go.countDown();
        List<Response> out = new ArrayList<>();
        for (Future<Response> f : futures) {
            out.add(f.get());
        }
        pool.shutdown();
        return out;
    }
}
