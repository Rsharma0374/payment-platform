package com.guardianservices.payments.recon.support;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.matching;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static io.restassured.RestAssured.given;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.guardianservices.payments.recon.job.ReconRunService;
import com.guardianservices.payments.recon.report.BreakRepository;
import com.guardianservices.payments.recon.report.BreakRow;
import com.guardianservices.payments.recon.report.ReportService;
import com.guardianservices.payments.recon.report.RunRepository;
import com.guardianservices.payments.recon.report.RunRow;
import io.micrometer.core.instrument.MeterRegistry;
import io.restassured.http.ContentType;
import io.restassured.specification.RequestSpecification;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Boots reconciliation against real Postgres, a stub standing in for the ledger and UAM, and a temp settlement
 * directory. Every test reconciles its own business date, so runs never collide.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"spring.kafka.bootstrap-servers=localhost:1"})
public abstract class ReconIntegrationTest {

    public static final String HEADER = "endToEndId,amountMinor,currency,status";
    private static final AtomicInteger DAYS = new AtomicInteger();
    private static final AtomicLong POSTING_IDS = new AtomicLong(1000);

    @LocalServerPort protected int port;
    @Autowired protected JdbcTemplate jdbc;
    @Autowired protected ObjectMapper mapper;
    @Autowired protected ReconRunService runService;
    @Autowired protected RunRepository runs;
    @Autowired protected BreakRepository breaks;
    @Autowired protected ReportService reports;
    @Autowired protected MeterRegistry meters;

    @DynamicPropertySource
    static void environment(DynamicPropertyRegistry registry) {
        TestEnv.register(registry);
    }

    /** UAM login always works unless a test overrides it; the token is what the ledger stub insists on. */
    @BeforeEach
    void stubUam() {
        TestEnv.LEDGER.resetAll();
        Base64.Encoder b = Base64.getUrlEncoder().withoutPadding();
        String token = b.encodeToString("{\"alg\":\"RS256\"}".getBytes()) + "."
                + b.encodeToString(("{\"sub\":\"recon-svc\",\"exp\":" + Instant.now().plusSeconds(3600).getEpochSecond()
                + "}").getBytes()) + ".sig";
        TestEnv.LEDGER.stubFor(post(urlPathEqualTo("/auth-service/v1/auth/service-token")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json")
                .withBody("{\"accessToken\":\"" + token + "\"}")));
    }

    // ------------------------------------------------------------------ dates and files

    /** A distinct past business date for each call. */
    protected static LocalDate newDate() {
        return LocalDate.of(2025, 1, 1).plusDays(DAYS.incrementAndGet());
    }

    protected void settlementFile(LocalDate date, String... rows) {
        writeFile(date, (HEADER + "\n" + String.join("\n", rows) + (rows.length == 0 ? "" : "\n"))
                .getBytes(StandardCharsets.UTF_8), true);
    }

    protected void writeFile(LocalDate date, byte[] content, boolean withManifest) {
        try {
            String name = "settlement-" + date + ".csv";
            Files.write(TestEnv.SETTLEMENT_DIR.resolve(name), content);
            if (withManifest) {
                Files.writeString(TestEnv.SETTLEMENT_DIR.resolve(name + ".sha256"), sha256(content) + "  " + name + "\n");
            }
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    protected static String sha256(byte[] content) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(content));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // ------------------------------------------------------------------ the ledger stub

    protected static String posting(String e2e, String description, String direction, String kind, long amount) {
        long id = POSTING_IDS.incrementAndGet();
        return "{\"postingId\":" + id + ",\"entryId\":\"e" + id + "\",\"transferId\":\"t" + id + "\",\"endToEndId\":"
                + (e2e == null ? "null" : "\"" + e2e + "\"") + ",\"kind\":\"" + kind + "\",\"description\":\""
                + description + "\",\"accountId\":\"ACC-900001\",\"direction\":\"" + direction + "\",\"amountMinor\":"
                + amount + ",\"currency\":\"INR\",\"postedAt\":\"2026-11-13T10:00:00Z\"}";
    }

    /** The posting that pays a settled payment out of the in-flight account. */
    protected static String paid(String e2e, long amount) {
        return posting(e2e, "CREDIT", "DR", "TRANSFER", amount);
    }

    protected void ledger(LocalDate date, String... postings) {
        TestEnv.LEDGER.stubFor(get(urlPathEqualTo("/api/v1/ledger/settlement-postings"))
                .withQueryParam("date", equalTo(date.toString())).withHeader("Authorization", matching("Bearer .+"))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json")
                        .withBody("{\"date\":\"" + date + "\",\"postings\":[" + String.join(",", postings) + "]}")));
    }

    /**
     * The standard day used across tests: A matches; B is only in the ledger; C only in the file; D differs in
     * amount; E is settled twice; F is a rejected row (ignored).
     */
    protected void aDayWithEveryKindOfBreak(LocalDate date) {
        ledger(date, paid("A-OK", 100), paid("B-ONLY-LEDGER", 200), paid("D-DIFF", 400), paid("E-DUP", 500));
        settlementFile(date, "A-OK,100,INR,SETTLED", "C-ONLY-FILE,300,INR,SETTLED", "D-DIFF,399,INR,SETTLED",
                "E-DUP,500,INR,SETTLED", "E-DUP,500,INR,SETTLED", "F-REJECTED,50,INR,REJECTED");
    }

    // ------------------------------------------------------------------ reading results

    protected List<BreakRow> breaksOf(RunRow run) {
        return breaks.forRun(run.runId(), 1000);
    }

    protected BreakRow breakOf(RunRow run, String e2e, String type) {
        return breaksOf(run).stream().filter(b -> b.endToEndId().equals(e2e) && b.type().equals(type)).findFirst()
                .orElseThrow(() -> new AssertionError("No " + type + " break for " + e2e));
    }

    protected double counter(String name, String tagKey, String tagValue) {
        return meters.counter(name, tagKey, tagValue).count();
    }

    protected int count(String sql, Object... args) {
        Integer n = jdbc.queryForObject(sql, Integer.class, args);
        return n == null ? 0 : n;
    }

    protected static UUID uuid(String s) {
        return UUID.fromString(s);
    }

    // ------------------------------------------------------------------ REST

    protected RequestSpecification api() {
        return given().port(port).contentType(ContentType.JSON);
    }

    protected RequestSpecification as(String subject, String... roles) {
        return api().auth().oauth2(TestEnv.token(subject, roles));
    }
}
