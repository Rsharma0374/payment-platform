package com.guardianservices.payments.recon.report;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.notNullValue;

import com.guardianservices.payments.recon.support.ReconIntegrationTest;
import com.guardianservices.payments.recon.support.TestEnv;
import io.restassured.response.Response;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** POST /api/v1/recon/runs, the report, the CSV export and the break lifecycle (all OPS). */
class ReconApiIT extends ReconIntegrationTest {

    private Response runVia(String user, LocalDate date) {
        return as(user, "OPS").body(Map.of("businessDate", date.toString())).post("/api/v1/recon/runs");
    }

    private String breakId(LocalDate date, String e2e, String type) {
        List<Map<String, Object>> list = as("ops1", "OPS").get("/api/v1/recon/runs/{d}", date.toString()).path("breaks");
        return list.stream().filter(b -> e2e.equals(b.get("endToEndId")) && type.equals(b.get("type")))
                .map(b -> (String) b.get("breakId")).findFirst().orElseThrow();
    }

    // ---------------------------------------------------------------- run + report

    @Test
    void opsRunsADateAndReadsTheReport() {
        LocalDate date = newDate();
        aDayWithEveryKindOfBreak(date);

        runVia("ops1", date).then().statusCode(200).body("status", equalTo("COMPLETED"))
                .body("businessDate", equalTo(date.toString())).body("triggeredBy", equalTo("ops1"))
                .body("ledgerCount", equalTo(4)).body("settlementCount", equalTo(4)).body("matchedCount", equalTo(2))
                .body("breakCount", equalTo(4)).body("ignoredCount", equalTo(1)).body("runCount", equalTo(1))
                .body("settlementChecksum", notNullValue());

        as("ops1", "OPS").get("/api/v1/recon/runs/{d}", date.toString()).then().statusCode(200)
                .body("run.status", equalTo("COMPLETED")).body("totals.matched", equalTo(2))
                .body("totals.breaks", equalTo(4)).body("totals.openBreaks", equalTo(4))
                .body("totals.breaksByType.AMOUNT_MISMATCH", equalTo(1))
                .body("totals.breaksByType.MISSING_IN_LEDGER", equalTo(1))
                .body("totals.breaksByType.MISSING_IN_SETTLEMENT", equalTo(1))
                .body("totals.breaksByType.DUPLICATE_IN_SETTLEMENT", equalTo(1))
                .body("totals.breaksByStatus.OPEN", equalTo(4))
                .body("totals.ledgerTotalMinor", equalTo(1200)).body("totals.settlementTotalMinor", equalTo(1799))
                .body("totals.differenceMinor", equalTo(-599)).body("truncated", equalTo(false))
                .body("breaks", hasSize(4)).body("breaks.endToEndId", hasItem("D-DIFF"));
    }

    @Test
    void theRunEndpointIsIdempotent() {
        LocalDate date = newDate();
        aDayWithEveryKindOfBreak(date);
        String runId = runVia("ops1", date).path("runId");
        runVia("ops2", date).then().statusCode(200).body("runId", equalTo(runId)).body("runCount", equalTo(2))
                .body("breakCount", equalTo(4));
        as("ops1", "OPS").get("/api/v1/recon/runs/{d}", date.toString()).then().body("breaks", hasSize(4));
    }

    @Test
    void aFailedRunIs422WithTheReasonAndIsStillReportable() {
        LocalDate date = newDate();
        ledger(date);                                                              // but no settlement file
        runVia("ops1", date).then().statusCode(422).body("code", equalTo("RECON_FAILED"))
                .body("detail", containsString("no settlement file"));
        as("ops1", "OPS").get("/api/v1/recon/runs/{d}", date.toString()).then().statusCode(200)
                .body("run.status", equalTo("FAILED")).body("run.failureReason", containsString("no settlement file"))
                .body("breaks", hasSize(0));
    }

    @Test
    void aRunAlreadyInProgressIs409() throws Exception {
        LocalDate date = newDate();
        settlementFile(date, "A,1,INR,SETTLED");
        TestEnv.LEDGER.stubFor(get(urlPathEqualTo("/api/v1/ledger/settlement-postings"))
                .withQueryParam("date", com.github.tomakehurst.wiremock.client.WireMock.equalTo(date.toString()))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json").withFixedDelay(1500)
                        .withBody("{\"date\":\"" + date + "\",\"postings\":[" + paid("A", 1) + "]}")));
        var first = java.util.concurrent.CompletableFuture.supplyAsync(() -> runVia("ops1", date));
        // wait until the first run has actually claimed the date instead of guessing how long that takes
        for (int i = 0; i < 100 && jdbc.queryForObject(
                "SELECT count(*) FROM runs WHERE business_date = ? AND status = 'RUNNING'", Integer.class, date) == 0; i++) {
            Thread.sleep(100);
        }
        runVia("ops2", date).then().statusCode(409).body("code", equalTo("REQUEST_IN_PROGRESS"));
        assertThat(first.get().statusCode()).isEqualTo(200);
    }

    @Test
    void theRunRequestIsValidated() {
        LocalDate tomorrow = LocalDate.now(ZoneOffset.UTC).plusDays(1);
        for (String body : new String[] {"{}", "{\"businessDate\":null}", "{\"businessDate\":\"yesterday\"}",
                "{\"businessDate\":\"" + tomorrow + "\"}", "{\"businessDate\":\"1999-12-31\"}", "not json",
                "{\"businessDate\":\"2025-01-01\",\"force\":true}", "[]"}) {
            as("ops1", "OPS").body(body).post("/api/v1/recon/runs").then().statusCode(400);
        }
    }

    @Test
    void reportsListingsAndUnknownDates() {
        LocalDate date = newDate();
        aDayWithEveryKindOfBreak(date);
        runVia("ops1", date);
        as("ops1", "OPS").get("/api/v1/recon/runs").then().statusCode(200).body("businessDate", hasItem(date.toString()));
        as("ops1", "OPS").queryParam("limit", 1).get("/api/v1/recon/runs").then().body("$", hasSize(1));
        as("ops1", "OPS").get("/api/v1/recon/runs/{d}", "2000-02-02").then().statusCode(404);
        as("ops1", "OPS").get("/api/v1/recon/runs/{d}", "not-a-date").then().statusCode(400);
    }

    // ---------------------------------------------------------------- CSV export

    @Test
    void theBreaksExportAsCsv() {
        LocalDate date = newDate();
        aDayWithEveryKindOfBreak(date);
        runVia("ops1", date);

        Response res = as("ops1", "OPS").get("/api/v1/recon/runs/{d}/breaks.csv", date.toString());

        res.then().statusCode(200).header("Content-Type", containsString("text/csv"))
                .header("Content-Disposition", containsString("recon-breaks-" + date + ".csv"))
                .header("X-Content-Type-Options", equalTo("nosniff"));
        String[] lines = res.asString().split("\r\n");
        assertThat(lines).hasSize(5);                                              // header + 4 breaks
        assertThat(lines[0]).startsWith("breakId,endToEndId,type,status,ledgerAmountMinor");
        assertThat(res.asString()).contains("D-DIFF,AMOUNT_MISMATCH,OPEN,400,399,INR");
        assertThat(res.asString()).contains("B-ONLY-LEDGER,MISSING_IN_SETTLEMENT,OPEN,200,,INR");
        as("ops1", "OPS").get("/api/v1/recon/runs/{d}/breaks.csv", "2000-02-02").then().statusCode(404);
    }

    @Test
    void aMaliciousResolutionCannotBecomeASpreadsheetFormula() {
        LocalDate date = newDate();
        aDayWithEveryKindOfBreak(date);
        runVia("ops1", date);
        String id = breakId(date, "D-DIFF", "AMOUNT_MISMATCH");
        as("ops1", "OPS").body(Map.of("resolution", "=HYPERLINK(\"http://evil\",\"x\")")).post("/api/v1/recon/breaks/{id}/resolve", id)
                .then().statusCode(200);

        String csv = as("ops1", "OPS").get("/api/v1/recon/runs/{d}/breaks.csv", date.toString()).asString();

        assertThat(csv).doesNotContain(",=HYPERLINK").contains("'=HYPERLINK");
    }

    // ---------------------------------------------------------------- break lifecycle

    @Test
    void aBreakGoesOpenInvestigatingResolvedWithAFullHistory() {
        LocalDate date = newDate();
        aDayWithEveryKindOfBreak(date);
        runVia("ops1", date);
        String id = breakId(date, "B-ONLY-LEDGER", "MISSING_IN_SETTLEMENT");

        as("ops1", "OPS").post("/api/v1/recon/breaks/{id}/investigate", id).then().statusCode(200)
                .body("status", equalTo("INVESTIGATING"));
        as("ops2", "OPS").body(Map.of("resolution", "Scheme confirmed: settles T+1")).post("/api/v1/recon/breaks/{id}/resolve", id)
                .then().statusCode(200).body("status", equalTo("RESOLVED")).body("resolvedBy", equalTo("ops2"))
                .body("resolution", equalTo("Scheme confirmed: settles T+1")).body("resolvedAt", notNullValue());

        as("ops1", "OPS").get("/api/v1/recon/breaks/{id}", id).then().statusCode(200)
                .body("breakInfo.status", equalTo("RESOLVED"))
                .body("history.toStatus", org.hamcrest.Matchers.contains("OPEN", "INVESTIGATING", "RESOLVED"))
                .body("history.actor", org.hamcrest.Matchers.contains("system:recon", "ops1", "ops2"));
        as("ops1", "OPS").get("/api/v1/recon/runs/{d}", date.toString()).then().body("totals.openBreaks", equalTo(3))
                .body("totals.breaksByStatus.RESOLVED", equalTo(1));

        // SEC-08: run request and both break decisions are in the tamper-evident chain, which verifies
        assertThat(jdbc.queryForObject("SELECT actor FROM audit_log WHERE resource_id = ? AND action = 'BREAK_RESOLVED'",
                String.class, id)).isEqualTo("ops2");
        assertThat(jdbc.queryForObject("SELECT actor FROM audit_log WHERE resource_id = ? AND action = 'BREAK_INVESTIGATING'",
                String.class, id)).isEqualTo("ops1");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action = 'RECON_RUN_REQUESTED'", Integer.class))
                .isPositive();
        as("ops1", "OPS").get("/api/v1/audit/verify").then().statusCode(200).body("valid", equalTo(true));
        as("maker1", "MAKER").get("/api/v1/audit/verify").then().statusCode(403);
        assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> jdbc.update("DELETE FROM audit_log")))
                .hasRootCauseMessage("ERROR: permission denied for table audit_log");
    }

    @Test
    void anOpenBreakCanBeResolvedDirectlyButNotTwice() {
        LocalDate date = newDate();
        aDayWithEveryKindOfBreak(date);
        runVia("ops1", date);
        String id = breakId(date, "C-ONLY-FILE", "MISSING_IN_LEDGER");

        as("ops1", "OPS").body(Map.of("resolution", "Posted manually")).post("/api/v1/recon/breaks/{id}/resolve", id)
                .then().statusCode(200);
        as("ops1", "OPS").body(Map.of("resolution", "again")).post("/api/v1/recon/breaks/{id}/resolve", id)
                .then().statusCode(409).body("code", equalTo("INVALID_STATE"));
        as("ops1", "OPS").post("/api/v1/recon/breaks/{id}/investigate", id).then().statusCode(409);
        // and an investigated break cannot be investigated again
        String other = breakId(date, "E-DUP", "DUPLICATE_IN_SETTLEMENT");
        as("ops1", "OPS").post("/api/v1/recon/breaks/{id}/investigate", other).then().statusCode(200);
        as("ops1", "OPS").post("/api/v1/recon/breaks/{id}/investigate", other).then().statusCode(409);
    }

    @Test
    void resolvingNeedsAnExplanation() {
        LocalDate date = newDate();
        aDayWithEveryKindOfBreak(date);
        runVia("ops1", date);
        String id = breakId(date, "D-DIFF", "AMOUNT_MISMATCH");
        for (String body : new String[] {"{}", "{\"resolution\":\"\"}", "{\"resolution\":\"   \"}",
                "{\"resolution\":null}", "{\"resolution\":\"" + "x".repeat(501) + "\"}", "{\"resolution\":\"ok\",\"by\":\"me\"}"}) {
            as("ops1", "OPS").body(body).post("/api/v1/recon/breaks/{id}/resolve", id).then().statusCode(400);
        }
        as("ops1", "OPS").get("/api/v1/recon/breaks/{id}", id).then().body("breakInfo.status", equalTo("OPEN"));
    }

    @Test
    void unknownBreaksAndMalformedIdsAreClientErrors() {
        as("ops1", "OPS").get("/api/v1/recon/breaks/{id}", UUID.randomUUID()).then().statusCode(404);
        as("ops1", "OPS").post("/api/v1/recon/breaks/{id}/investigate", UUID.randomUUID()).then().statusCode(404);
        as("ops1", "OPS").body(Map.of("resolution", "x")).post("/api/v1/recon/breaks/{id}/resolve", UUID.randomUUID())
                .then().statusCode(404);
        as("ops1", "OPS").get("/api/v1/recon/breaks/{id}", "nope").then().statusCode(400);
    }

    // ---------------------------------------------------------------- who may do what

    @Test
    void everythingIsOpsOnly() {
        LocalDate date = newDate();
        aDayWithEveryKindOfBreak(date);
        runVia("ops1", date);
        String id = breakId(date, "D-DIFF", "AMOUNT_MISMATCH");
        for (String role : new String[] {"MAKER", "CHECKER", "ADMIN"}) {
            String u = "u-" + role;
            as(u, role).body(Map.of("businessDate", date.toString())).post("/api/v1/recon/runs").then().statusCode(403);
            as(u, role).get("/api/v1/recon/runs").then().statusCode(403);
            as(u, role).get("/api/v1/recon/runs/{d}", date.toString()).then().statusCode(403);
            as(u, role).get("/api/v1/recon/runs/{d}/breaks.csv", date.toString()).then().statusCode(403);
            as(u, role).get("/api/v1/recon/breaks/{id}", id).then().statusCode(403);
            as(u, role).post("/api/v1/recon/breaks/{id}/investigate", id).then().statusCode(403);
            as(u, role).body(Map.of("resolution", "x")).post("/api/v1/recon/breaks/{id}/resolve", id).then().statusCode(403);
        }
        api().body(Map.of("businessDate", date.toString())).post("/api/v1/recon/runs").then().statusCode(401);
        api().get("/api/v1/recon/runs/{d}", date.toString()).then().statusCode(401);
        // nothing changed
        as("ops1", "OPS").get("/api/v1/recon/breaks/{id}", id).then().body("breakInfo.status", equalTo("OPEN"));
    }
}
