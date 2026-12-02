package com.guardianservices.payments.api.bdd;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.guardianservices.payments.api.status.StatusUpdateService;
import com.guardianservices.payments.api.support.TestEnv;
import com.guardianservices.payments.common.events.EventEnvelope;
import com.guardianservices.payments.common.events.Topics;
import com.guardianservices.payments.common.ids.Ids;
import io.cucumber.java.en.Given;
import io.cucumber.java.en.Then;
import io.cucumber.java.en.When;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

public class TransferLifecycleSteps {

    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper mapper;
    @Autowired StatusUpdateService statusService;

    private String maker;
    private String checker;
    private String ops;
    private String endToEndId;
    private String idempotencyKey;
    private Map<String, Object> lastBody;
    private Response first;
    private Response last;
    private String transferId;

    private RequestSpecification as(String subject, String... roles) {
        return given().port(port).contentType(ContentType.JSON).auth().oauth2(TestEnv.token(subject, roles));
    }

    private Map<String, Object> transfer(long amount) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("endToEndId", endToEndId);
        b.put("debtorAccount", "ACC-1001");
        b.put("creditorAccount", "ACC-1002");
        b.put("instructedAmount", Map.of("minorUnits", amount, "currency", "INR"));
        b.put("remittanceInfo", "BDD scenario");
        return b;
    }

    @Given("a maker, a checker and an ops user with valid UAM tokens")
    public void users() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        maker = "maker-" + suffix;
        checker = "checker-" + suffix;
        ops = "ops-" + suffix;
        endToEndId = "E2E-" + suffix;
        idempotencyKey = UUID.randomUUID().toString();
    }

    private void submit(long amount, String key) {
        lastBody = transfer(amount);
        last = as(maker, "MAKER").header("Idempotency-Key", key).body(lastBody).post("/api/v1/transfers");
        if (first == null) {
            first = last;
        }
        if (last.statusCode() == 202) {
            transferId = last.path("transferId");
        }
    }

    @When("the maker submits a transfer of {long} minor units")
    public void submits(long amount) {
        first = null;
        submit(amount, idempotencyKey);
    }

    @When("the maker submits a transfer of {long} minor units with key {string}")
    public void submitsWithKey(long amount, String key) {
        first = null;
        idempotencyKey = key;
        submit(amount, key);
    }

    @When("the maker submits the same transfer again with the same key")
    public void resubmits() {
        last = as(maker, "MAKER").header("Idempotency-Key", idempotencyKey).body(lastBody).post("/api/v1/transfers");
    }

    @When("the maker submits a transfer of {long} minor units with the same key")
    public void submitsDifferentWithSameKey(long amount) {
        submit(amount, idempotencyKey);
    }

    @When("the checker approves the transfer")
    public void approves() {
        last = as(checker, "CHECKER").post("/api/v1/transfers/{id}/approve", transferId);
        assertThat(last.statusCode()).isEqualTo(200);
    }

    @When("the checker rejects the transfer with reason {string}")
    public void rejects(String reason) {
        last = as(checker, "CHECKER").body(Map.of("reason", reason)).post("/api/v1/transfers/{id}/reject", transferId);
        assertThat(last.statusCode()).isEqualTo(200);
    }

    @When("the maker tries to approve the transfer using a token that also has the CHECKER role")
    public void makerApprovesOwn() {
        last = as(maker, "MAKER", "CHECKER").post("/api/v1/transfers/{id}/approve", transferId);
    }

    @When("the orchestrator reports the statuses {string}")
    public void reports(String statuses) {
        for (String s : statuses.split(",\\s*")) {
            statusService.apply(new EventEnvelope(Ids.newId(), "TransferStatusChanged", 1, Instant.now(), "bdd", null,
                    "saga", transferId, "orchestrator", mapper.valueToTree(Map.of("status", s))));
        }
    }

    @When("the orchestrator reports failure {string}")
    public void reportsFailure(String reason) {
        statusService.apply(new EventEnvelope(Ids.newId(), "TransferStatusChanged", 1, Instant.now(), "bdd", null,
                "saga", transferId, "orchestrator", mapper.valueToTree(Map.of("status", "FAILED", "reason", reason))));
    }

    @Then("the response status is {int} and the transfer status is {string}")
    public void statusAndTransferStatus(int http, String status) {
        assertThat(last.statusCode()).isEqualTo(http);
        assertThat((String) last.path("status")).isEqualTo(status);
    }

    @Then("the response status is {int} with error code {string}")
    public void errorCode(int http, String code) {
        assertThat(last.statusCode()).isEqualTo(http);
        assertThat((String) last.path("code")).isEqualTo(code);
    }

    @Then("the transfer status is {string}")
    public void transferStatus(String status) {
        assertThat(jdbc.queryForObject("SELECT status FROM transfers WHERE transfer_id = ?::uuid", String.class,
                transferId)).isEqualTo(status);
    }

    @Then("the maker sees the transfer as {string}")
    public void makerSees(String status) {
        Response res = as(maker, "MAKER").get("/api/v1/transfers/{id}", transferId);
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat((String) res.path("status")).isEqualTo(status);
    }

    @Then("exactly {int} TransferAccepted event(s) is/are queued for it")
    public void eventsQueued(int n) {
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox WHERE key = ? AND topic = ? "
                + "AND payload->>'type' = 'TransferAccepted'", Integer.class, transferId, Topics.TRANSFER_EVENTS))
                .isEqualTo(n);
    }

    @Then("the second response is a replay of the first")
    public void replay() {
        assertThat(last.statusCode()).isEqualTo(202);
        assertThat(last.header("Idempotent-Replay")).isEqualTo("true");
        assertThat(last.asString()).isEqualTo(first.asString());
    }

    @Then("only {int} transfer exists for that endToEndId")
    public void onlyOne(int n) {
        assertThat(jdbc.queryForObject("SELECT count(*) FROM transfers WHERE maker_user_id = ? AND end_to_end_id = ?",
                Integer.class, maker, endToEndId)).isEqualTo(n);
    }

    @Then("a different maker asking for the transfer gets {int}")
    public void otherMaker(int http) {
        assertThat(as("someone-else", "MAKER").get("/api/v1/transfers/{id}", transferId).statusCode()).isEqualTo(http);
    }

    @Then("the checker can read the transfer")
    public void checkerReads() {
        assertThat(as(checker, "CHECKER").get("/api/v1/transfers/{id}", transferId).statusCode()).isEqualTo(200);
        assertThat(as(ops, "OPS").get("/api/v1/transfers/{id}", transferId).statusCode()).isEqualTo(200);
    }
}
