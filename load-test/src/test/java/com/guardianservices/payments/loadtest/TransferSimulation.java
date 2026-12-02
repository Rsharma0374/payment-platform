package com.guardianservices.payments.loadtest;

import static io.gatling.javaapi.core.CoreDsl.StringBody;
import static io.gatling.javaapi.core.CoreDsl.constantConcurrentUsers;
import static io.gatling.javaapi.core.CoreDsl.details;
import static io.gatling.javaapi.core.CoreDsl.exec;
import static io.gatling.javaapi.core.CoreDsl.global;
import static io.gatling.javaapi.core.CoreDsl.group;
import static io.gatling.javaapi.core.CoreDsl.jsonPath;
import static io.gatling.javaapi.core.CoreDsl.pause;
import static io.gatling.javaapi.core.CoreDsl.rampConcurrentUsers;
import static io.gatling.javaapi.core.CoreDsl.scenario;
import static io.gatling.javaapi.http.HttpDsl.http;
import static io.gatling.javaapi.http.HttpDsl.status;

import io.gatling.javaapi.core.ScenarioBuilder;
import io.gatling.javaapi.core.Simulation;
import io.gatling.javaapi.http.HttpProtocolBuilder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

/**
 * Closed-model load: {@code -Dusers} virtual users, each looping "submit a transfer, poll until it settles, confirm it
 * COMPLETED", for {@code -Dduration} seconds. Passes only if the HTTP numbers meet the assertions AND the ledger's money
 * is exactly where it was before (see {@link LedgerSnapshot#violationsAfter}); the latter is written to
 * {@code target/ledger-invariants.txt}, which run.sh turns into the exit code.
 *
 * <p>Debtors are taken round-robin from a pre-seeded pool so no debtor trips the fraud velocity rule (5 per minute):
 * the test measures the platform's throughput, not the fraud queue. Parameters (all {@code -D}): users, duration, ramp,
 * pool, poolStart, apiUrl, ledgerUrl, privateKey (PKCS#8 PEM, required), kid, issuer, p95Millis.
 */
public class TransferSimulation extends Simulation {

    private static final int USERS = Integer.getInteger("users", 50);
    private static final int DURATION = Integer.getInteger("duration", 60);
    private static final int RAMP = Integer.getInteger("ramp", 10);
    private static final int POOL = Integer.getInteger("pool", 5000);
    private static final long POOL_START = Long.getLong("poolStart", 3_000_000L);
    private static final String API = System.getProperty("apiUrl", "http://localhost:10010");
    private static final String LEDGER = System.getProperty("ledgerUrl", "http://localhost:10012");
    private static final String MAKER = System.getProperty("maker", "load-maker");   // owner_ref of every pool account
    private static final long P95_MILLIS = Long.getLong("p95Millis", 5_000L);
    private static final int MAX_POLLS = 600;                                         // 600 x 100 ms = 60 s per transfer
    private static final Set<String> FINAL = Set.of("COMPLETED", "FAILED", "REJECTED", "EXPIRED", "FRAUD_HOLD");

    private static final AtomicLong NEXT = new AtomicLong();
    private static final Path INVARIANTS = Path.of("target", "ledger-invariants.txt");

    private final String makerToken;
    private final String opsToken;
    private LedgerSnapshot before;

    public TransferSimulation() {
        try {
            String key = System.getProperty("privateKey");
            if (key == null) {
                throw new IllegalStateException("-DprivateKey=<PKCS#8 PEM whose public key the services trust> is required");
            }
            JwtMinter minter = new JwtMinter(Path.of(key), System.getProperty("kid", "live-1"),
                    System.getProperty("issuer", "https://uam.guardianservices.in"));
            long validFor = RAMP + DURATION + 900L;
            makerToken = minter.mint(MAKER, List.of("MAKER"), validFor);
            opsToken = minter.mint("load-ops", List.of("OPS"), validFor + 600);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("cannot set up tokens", e);
        }

        HttpProtocolBuilder protocol = http.baseUrl(API).acceptHeader("application/json")
                .contentTypeHeader("application/json").authorizationHeader("Bearer " + makerToken)
                .disableCaching().userAgentHeader("payments-gatling");

        java.util.Iterator<Map<String, Object>> feeder = Stream.generate(() -> {
            long i = NEXT.getAndIncrement();
            long debtor = POOL_START + (i % POOL);
            long creditor = POOL_START + ((i + POOL / 2 + 1) % POOL);
            return Map.<String, Object>of(
                    "debtor", "ACC-" + debtor, "creditor", "ACC-" + creditor,
                    "amount", ThreadLocalRandom.current().nextLong(100, 5_001),
                    "e2e", "LT-" + UUID.randomUUID().toString().replace("-", "").substring(0, 24),
                    "idem", UUID.randomUUID().toString());
        }).iterator();

        ScenarioBuilder transfer = scenario("transfer").feed(feeder).group("submit-to-completed").on(
                io.gatling.javaapi.core.CoreDsl.exitBlockOnFail().on(
                        exec(http("submit").post("/api/v1/transfers").header("Idempotency-Key", "#{idem}")
                                .body(StringBody("{\"endToEndId\":\"#{e2e}\",\"debtorAccount\":\"#{debtor}\","
                                        + "\"creditorAccount\":\"#{creditor}\",\"instructedAmount\":{\"minorUnits\":#{amount},"
                                        + "\"currency\":\"INR\"},\"remittanceInfo\":\"load test\"}"))
                                .check(status().in(200, 201, 202), jsonPath("$.transferId").saveAs("transferId")))
                                .exec(s -> s.set("polls", 0).set("state", "ACCEPTED"))
                                .asLongAs(s -> !FINAL.contains(s.getString("state")) && s.getInt("polls") < MAX_POLLS).on(
                                        pause(Duration.ofMillis(100))
                                                .exec(http("poll").get("/api/v1/transfers/#{transferId}")
                                                        .check(status().is(200), jsonPath("$.status").saveAs("state")))
                                                .exec(s -> s.set("polls", s.getInt("polls") + 1)))
                                .exec(http("confirm").get("/api/v1/transfers/#{transferId}")
                                        .check(jsonPath("$.status").is("COMPLETED")))));

        setUp(transfer.injectClosed(
                rampConcurrentUsers(1).to(USERS).during(Duration.ofSeconds(RAMP)),
                constantConcurrentUsers(USERS).during(Duration.ofSeconds(DURATION))))
                .protocols(protocol)
                .assertions(
                        global().successfulRequests().percent().gte(99.0),
                        details("submit-to-completed").responseTime().percentile(95).lt((int) P95_MILLIS));
    }

    @Override
    public void before() {
        try {
            Files.createDirectories(INVARIANTS.getParent());
            Files.deleteIfExists(INVARIANTS);
            before = LedgerSnapshot.fetch(LEDGER, opsToken, "INR");
            System.out.println("Ledger BEFORE: " + before);
        } catch (Exception e) {
            throw new IllegalStateException("Cannot read the ledger trial balance before the run: " + e.getMessage(), e);
        }
    }

    @Override
    public void after() {
        try {
            // Gatling returns when its users are done; the saga may still be settling the last transfers
            LedgerSnapshot after = LedgerSnapshot.fetch(LEDGER, opsToken, "INR");
            List<String> violations = after.violationsAfter(before);
            for (int i = 0; i < 60 && !violations.isEmpty(); i++) {
                Thread.sleep(1_000);
                after = LedgerSnapshot.fetch(LEDGER, opsToken, "INR");
                violations = after.violationsAfter(before);
            }
            String report = "BEFORE " + before + "\nAFTER  " + after + "\n"
                    + (violations.isEmpty() ? "LEDGER INVARIANTS HOLD" : "LEDGER INVARIANTS VIOLATED:\n  " + String.join("\n  ", violations));
            System.out.println(report);
            Files.writeString(INVARIANTS, report + "\n");
        } catch (Exception e) {
            try {
                Files.writeString(INVARIANTS, "LEDGER INVARIANTS VIOLATED:\n  could not verify: " + e + "\n");
            } catch (java.io.IOException ignored) {
                // the missing file already makes run.sh fail
            }
        }
    }
}
