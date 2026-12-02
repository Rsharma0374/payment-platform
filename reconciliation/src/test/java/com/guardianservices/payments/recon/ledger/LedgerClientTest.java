package com.guardianservices.payments.recon.ledger;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.matching;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.guardianservices.payments.recon.config.ReconProperties;
import com.guardianservices.payments.recon.matching.LedgerPosting;
import io.github.resilience4j.core.IntervalFunction;
import io.github.resilience4j.retry.RetryConfig;
import io.github.resilience4j.retry.RetryRegistry;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The ledger read client and the UAM service-account login, against a stub that behaves like both. */
class LedgerClientTest {

    private static final LocalDate DATE = LocalDate.of(2026, 11, 13);
    private static WireMockServer server;
    private UamLoginTokenProvider tokens;
    private LedgerClient client;

    @BeforeAll
    static void start() {
        server = new WireMockServer(WireMockConfiguration.options().dynamicPort());
        server.start();
    }

    @AfterAll
    static void stop() {
        server.stop();
    }

    /** An unsigned JWT-shaped token carrying only an expiry (the client reads nothing else from it). */
    private static String jwt(long expEpochSeconds) {
        Base64.Encoder b = Base64.getUrlEncoder().withoutPadding();
        return b.encodeToString("{\"alg\":\"RS256\"}".getBytes()) + "."
                + b.encodeToString(("{\"sub\":\"recon-svc\",\"exp\":" + expEpochSeconds + "}").getBytes()) + ".sig";
    }

    private ReconProperties props(String username, String password) {
        return new ReconProperties("0 30 23 * * *", "UTC",
                new ReconProperties.Settlement("filesystem", "./x", true, 1000,
                        new ReconProperties.S3("b", "us-east-1", null, null, null)),
                new ReconProperties.Ledger("http://localhost:" + server.port(), 2),
                new ReconProperties.Uam("http://localhost:" + server.port() + "/auth-service/v1/auth/service-token",
                        "payments", username, password));
    }

    /** The production policy (3 attempts, exponential x2, +/-50 % jitter) with a short base so tests stay fast. */
    private static RetryRegistry fastRetries() {
        return RetryRegistry.of(RetryConfig.custom().maxAttempts(3)
                .intervalFunction(IntervalFunction.ofExponentialRandomBackoff(Duration.ofMillis(10), 2.0, 0.5)).build());
    }

    private void init(String username, String password) {
        ReconProperties p = props(username, password);
        RetryRegistry retries = fastRetries();
        tokens = new UamLoginTokenProvider(p, new ObjectMapper(), retries);
        client = new LedgerClient(p, tokens, retries);
    }

    private static String page(String postings, String next) {
        return "{\"date\":\"2026-11-13\",\"postings\":[" + postings + "]" + (next == null ? "" : ",\"nextAfterId\":" + next)
                + ",\"somethingNew\":true}";
    }

    private static String posting(long id, String e2e) {
        return "{\"postingId\":" + id + ",\"entryId\":\"e" + id + "\",\"transferId\":\"t" + id + "\",\"endToEndId\":\"" + e2e
                + "\",\"kind\":\"TRANSFER\",\"description\":\"CREDIT\",\"accountId\":\"ACC-900001\",\"direction\":\"DR\","
                + "\"amountMinor\":100,\"currency\":\"INR\",\"postedAt\":\"2026-11-13T10:00:00Z\",\"extra\":\"ignored\"}";
    }

    @BeforeEach
    void reset() {
        server.resetAll();
        server.stubFor(post(urlPathEqualTo("/auth-service/v1/auth/service-token")).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"accessToken\":\"" + jwt(Instant.now().plusSeconds(3600).getEpochSecond()) + "\"}")));
        init("recon-svc", "s3cret-service-password");
    }

    // ---------------------------------------------------------------- UAM service-account login

    @Test
    void logsInWithTheProductAndServiceAccountAndCachesTheToken() {
        String first = tokens.token();
        String second = tokens.token();
        assertThat(second).isEqualTo(first);
        server.verify(1, postRequestedFor(urlPathEqualTo("/auth-service/v1/auth/service-token"))
                .withRequestBody(matching(".*\"productName\"\\s*:\\s*\"payments\".*"))
                .withRequestBody(matching(".*\"username\"\\s*:\\s*\"recon-svc\".*")));
    }

    @Test
    void refreshesBeforeTheTokenExpires() {
        server.stubFor(post(urlPathEqualTo("/auth-service/v1/auth/service-token")).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"accessToken\":\"" + jwt(Instant.now().plusSeconds(30).getEpochSecond()) + "\"}")));
        tokens.token();
        tokens.token();                                        // expires in 30 s, inside the 60 s refresh margin
        server.verify(2, postRequestedFor(urlPathEqualTo("/auth-service/v1/auth/service-token")));
    }

    @Test
    void invalidateForcesANewLogin() {
        tokens.token();
        tokens.invalidate();
        tokens.token();
        server.verify(2, postRequestedFor(urlPathEqualTo("/auth-service/v1/auth/service-token")));
    }

    @Test
    void anUnconfiguredServiceAccountFailsFastWithoutCallingUam() {
        for (String[] creds : new String[][] {{null, null}, {"", ""}, {"recon-svc", ""}, {"", "pw"}, {"recon-svc", null}}) {
            init(creds[0], creds[1]);
            assertThatThrownBy(() -> tokens.token()).isInstanceOf(LedgerUnavailableException.class)
                    .hasMessageContaining("not configured");
        }
        server.verify(0, postRequestedFor(urlPathEqualTo("/auth-service/v1/auth/service-token")));
    }

    @Test
    void aFailedLoginIsReportedWithoutLeakingTheCredentials() {
        server.stubFor(post(urlPathEqualTo("/auth-service/v1/auth/service-token"))
                .willReturn(aResponse().withStatus(401).withBody("{\"error\":\"bad credentials\"}")));
        assertThatThrownBy(() -> tokens.token()).isInstanceOf(LedgerUnavailableException.class)
                .hasMessageContaining("UAM login failed")
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain("s3cret-service-password"));
        server.stubFor(post(urlPathEqualTo("/auth-service/v1/auth/service-token"))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json")
                        .withBody("{\"noToken\":true}")));
        assertThatThrownBy(() -> tokens.token()).hasMessageContaining("no accessToken");
    }

    // ---------------------------------------------------------------- ledger paging

    @Test
    void walksThePagesWithTheCursorAndSendsTheServiceToken() {
        server.stubFor(get(urlPathEqualTo("/api/v1/ledger/settlement-postings")).withQueryParam("afterId", equalTo("0"))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json")
                        .withBody(page(posting(1, "E-1") + "," + posting(2, "E-2"), "2"))));
        server.stubFor(get(urlPathEqualTo("/api/v1/ledger/settlement-postings")).withQueryParam("afterId", equalTo("2"))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json")
                        .withBody(page(posting(3, "E-3"), null))));

        List<LedgerPosting> all = client.settlementPostings(DATE);

        assertThat(all).extracting(LedgerPosting::endToEndId).containsExactly("E-1", "E-2", "E-3");
        assertThat(all.get(0).amountMinor()).isEqualTo(100);
        server.verify(getRequestedFor(urlPathEqualTo("/api/v1/ledger/settlement-postings"))
                .withQueryParam("date", equalTo("2026-11-13")).withQueryParam("limit", equalTo("2"))
                .withHeader("Authorization", matching("Bearer .+\\..+\\..+")));
    }

    @Test
    void anEmptyDayIsAnEmptyList() {
        server.stubFor(get(urlPathEqualTo("/api/v1/ledger/settlement-postings")).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json").withBody(page("", null))));
        assertThat(client.settlementPostings(DATE)).isEmpty();
    }

    @Test
    void aStaleTokenIsRefreshedOnceThenTheCallSucceeds() {
        server.stubFor(get(urlPathEqualTo("/api/v1/ledger/settlement-postings"))
                .inScenario("stale").whenScenarioStateIs("Started").willReturn(aResponse().withStatus(401))
                .willSetStateTo("fresh"));
        server.stubFor(get(urlPathEqualTo("/api/v1/ledger/settlement-postings"))
                .inScenario("stale").whenScenarioStateIs("fresh").willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json").withBody(page(posting(1, "E-1"), null))));

        assertThat(client.settlementPostings(DATE)).hasSize(1);
        server.verify(2, postRequestedFor(urlPathEqualTo("/auth-service/v1/auth/service-token")));   // logged in again
    }

    @Test
    void aLedgerThatKeepsSaying401IsNotRetriedForever() {
        server.stubFor(get(urlPathEqualTo("/api/v1/ledger/settlement-postings")).willReturn(aResponse().withStatus(401)));
        assertThatThrownBy(() -> client.settlementPostings(DATE)).isInstanceOf(LedgerUnavailableException.class)
                .hasMessageContaining("401");
        server.verify(2, getRequestedFor(urlPathEqualTo("/api/v1/ledger/settlement-postings")));
    }

    @Test
    void serverErrorsAndForbiddenFailTheRun() {
        for (int status : new int[] {403, 404, 500, 503}) {
            server.stubFor(get(urlPathEqualTo("/api/v1/ledger/settlement-postings")).willReturn(aResponse().withStatus(status)));
            assertThatThrownBy(() -> client.settlementPostings(DATE)).as("status " + status)
                    .isInstanceOf(LedgerUnavailableException.class).hasMessageContaining(String.valueOf(status));
        }
    }

    @Test
    void aCursorThatDoesNotAdvanceIsDetectedInsteadOfLoopingForever() {
        server.stubFor(get(urlPathEqualTo("/api/v1/ledger/settlement-postings")).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json").withBody(page(posting(1, "E-1"), "0"))));
        assertThatThrownBy(() -> client.settlementPostings(DATE)).isInstanceOf(LedgerUnavailableException.class)
                .hasMessageContaining("cursor");
    }

    @Test
    void malformedAndEmptyResponsesAreFailuresNotEmptyDays() {
        server.stubFor(get(urlPathEqualTo("/api/v1/ledger/settlement-postings")).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json").withBody("not json")));
        assertThatThrownBy(() -> client.settlementPostings(DATE)).isInstanceOf(LedgerUnavailableException.class);
        server.stubFor(get(urlPathEqualTo("/api/v1/ledger/settlement-postings")).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json").withBody("{}")));
        assertThatThrownBy(() -> client.settlementPostings(DATE)).isInstanceOf(LedgerUnavailableException.class);
    }

    @Test
    void anUnreachableLedgerIsReportedAsUnavailable() {
        ReconProperties dead = new ReconProperties("0 30 23 * * *", "UTC",
                new ReconProperties.Settlement("filesystem", "./x", true, 1000,
                        new ReconProperties.S3("b", "us-east-1", null, null, null)),
                new ReconProperties.Ledger("http://localhost:1", 500),
                new ReconProperties.Uam("http://localhost:" + server.port() + "/auth-service/v1/auth/service-token",
                        "payments", "recon-svc", "pw"));
        RetryRegistry retries = fastRetries();
        LedgerClient unreachable = new LedgerClient(dead, new UamLoginTokenProvider(dead, new ObjectMapper(), retries),
                retries);
        assertThatThrownBy(() -> unreachable.settlementPostings(DATE)).isInstanceOf(LedgerUnavailableException.class)
                .hasMessageContaining("Cannot reach the ledger");
    }

    // ---------------------------------------------------------------- retry with jitter (ARCHITECTURE section 14)

    private static void ledgerAnswers(int status) {
        server.stubFor(get(urlPathEqualTo("/api/v1/ledger/settlement-postings")).willReturn(aResponse().withStatus(status)));
    }

    @Test
    void aTransientLedgerFailureIsRetriedUntilItSucceeds() {
        server.stubFor(get(urlPathEqualTo("/api/v1/ledger/settlement-postings")).inScenario("flaky")
                .whenScenarioStateIs("Started").willReturn(aResponse().withStatus(503)).willSetStateTo("second"));
        server.stubFor(get(urlPathEqualTo("/api/v1/ledger/settlement-postings")).inScenario("flaky")
                .whenScenarioStateIs("second").willReturn(aResponse().withStatus(429)).willSetStateTo("third"));
        server.stubFor(get(urlPathEqualTo("/api/v1/ledger/settlement-postings")).inScenario("flaky")
                .whenScenarioStateIs("third").willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json").withBody(page(posting(1, "E-1"), null))));

        assertThat(client.settlementPostings(DATE)).hasSize(1);
        server.verify(3, getRequestedFor(urlPathEqualTo("/api/v1/ledger/settlement-postings")));
    }

    @Test
    void aLedgerThatStaysDownIsTriedExactlyThreeTimesThenTheRunFails() {
        ledgerAnswers(503);
        assertThatThrownBy(() -> client.settlementPostings(DATE)).isInstanceOf(LedgerUnavailableException.class)
                .hasMessageContaining("503");
        server.verify(3, getRequestedFor(urlPathEqualTo("/api/v1/ledger/settlement-postings")));
    }

    @Test
    void failuresARetryCannotFixAreNeverRetried() {
        for (int status : new int[] {400, 403, 404}) {
            server.resetRequests();
            ledgerAnswers(status);
            assertThatThrownBy(() -> client.settlementPostings(DATE)).as("status " + status)
                    .isInstanceOf(LedgerUnavailableException.class);
            server.verify(1, getRequestedFor(urlPathEqualTo("/api/v1/ledger/settlement-postings")));
        }
    }

    @Test
    void anUnreachableLedgerIsRetriedBecauseNetworkErrorsAreTransient() {
        ReconProperties dead = new ReconProperties("0 30 23 * * *", "UTC",
                new ReconProperties.Settlement("filesystem", "./x", true, 1000,
                        new ReconProperties.S3("b", "us-east-1", null, null, null)),
                new ReconProperties.Ledger("http://localhost:1", 500),
                new ReconProperties.Uam("http://localhost:" + server.port() + "/auth-service/v1/auth/service-token",
                        "payments", "recon-svc", "pw"));
        RetryRegistry retries = fastRetries();
        LedgerClient unreachable = new LedgerClient(dead, new UamLoginTokenProvider(dead, new ObjectMapper(), retries),
                retries);
        assertThatThrownBy(() -> unreachable.settlementPostings(DATE)).isInstanceOf(LedgerUnavailableException.class)
                .satisfies(e -> assertThat(((LedgerUnavailableException) e).isRetryable()).isTrue());
        assertThat(retries.retry("ledger-read").getMetrics().getNumberOfFailedCallsWithRetryAttempt()).isEqualTo(1);
    }

    @Test
    void aFlakyUamLoginIsRetriedButWrongCredentialsAreNot() {
        server.stubFor(post(urlPathEqualTo("/auth-service/v1/auth/service-token")).inScenario("uam")
                .whenScenarioStateIs("Started").willReturn(aResponse().withStatus(502)).willSetStateTo("up"));
        server.stubFor(post(urlPathEqualTo("/auth-service/v1/auth/service-token")).inScenario("uam")
                .whenScenarioStateIs("up").willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json")
                        .withBody("{\"accessToken\":\"" + jwt(Instant.now().plusSeconds(3600).getEpochSecond()) + "\"}")));
        assertThat(tokens.token()).isNotBlank();
        server.verify(2, postRequestedFor(urlPathEqualTo("/auth-service/v1/auth/service-token")));

        server.resetAll();
        server.stubFor(post(urlPathEqualTo("/auth-service/v1/auth/service-token")).willReturn(aResponse().withStatus(401)));
        init("recon-svc", "wrong");
        assertThatThrownBy(() -> tokens.token()).isInstanceOf(LedgerUnavailableException.class);
        server.verify(1, postRequestedFor(urlPathEqualTo("/auth-service/v1/auth/service-token")));   // no hammering the login
    }

    @Test
    void theBackoffIsExponentialAndJitteredSoCallersDoNotRetryInLockstep() {
        // the production values from application.yml: 200 ms, x2, +/-50 %
        IntervalFunction backoff = IntervalFunction.ofExponentialRandomBackoff(Duration.ofMillis(200), 2.0, 0.5);
        java.util.Set<Long> second = new java.util.HashSet<>();
        for (int i = 0; i < 200; i++) {
            long first = backoff.apply(1);
            long next = backoff.apply(2);
            assertThat(first).isBetween(100L, 300L);                 // 200 ms +/- 50 %
            assertThat(next).isBetween(200L, 600L);                  // 400 ms +/- 50 %
            second.add(next);
        }
        assertThat(second.size()).as("jittered: callers wait different times").isGreaterThan(50);
    }
}
