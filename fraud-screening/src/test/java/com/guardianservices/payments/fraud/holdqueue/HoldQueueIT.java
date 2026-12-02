package com.guardianservices.payments.fraud.holdqueue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;

import com.guardianservices.payments.common.events.EventEnvelope;
import com.guardianservices.payments.common.events.Topics;
import com.guardianservices.payments.fraud.support.FraudIntegrationTest;
import io.restassured.response.Response;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

/** README "Fraud service returns HOLD": parks in FRAUD_HOLD, a CHECKER releases or rejects from the hold queue. */
class HoldQueueIT extends FraudIntegrationTest {

    /** A held transfer made by {@code maker}. */
    private Screened held(String maker) {
        Screened s = screen(account(), account(), 100_000_000, maker, null);
        assertThat(s.reply().type()).isEqualTo("ScreeningHeld");
        return s;
    }

    private String status(String holdId) {
        return jdbc.queryForObject("SELECT status FROM holds WHERE hold_id = ?::uuid", String.class, holdId);
    }

    @Test
    void checkersAndOpsSeeTheOpenQueueOthersDoNot() {
        Screened s = held("maker1");
        String holdId = holdIdFor(s.transferId());

        as(user("c"), "CHECKER").get("/api/v1/fraud/holds").then().statusCode(200)
                .body("holdId", hasItem(holdId)).body("find { it.holdId == '" + holdId + "' }.status", equalTo("OPEN"))
                .body("find { it.holdId == '" + holdId + "' }.amountMinor", equalTo(100_000_000))
                .body("find { it.holdId == '" + holdId + "' }.makerUserId", equalTo("maker1"));
        as(user("o"), "OPS").get("/api/v1/fraud/holds").then().statusCode(200).body("holdId", hasItem(holdId));
        as(user("c"), "CHECKER").get("/api/v1/fraud/holds/{id}", holdId).then().statusCode(200)
                .body("transferId", equalTo(s.transferId())).body("reason", equalTo("SINGLE_AMOUNT"));

        for (String role : new String[] {"MAKER", "ADMIN"}) {
            as(user("u"), role).get("/api/v1/fraud/holds").then().statusCode(403);
            as(user("u"), role).get("/api/v1/fraud/holds/{id}", holdId).then().statusCode(403);
        }
        as(user("u")).get("/api/v1/fraud/holds").then().statusCode(403);
        api().get("/api/v1/fraud/holds").then().statusCode(401);
    }

    @Test
    void releaseReEmitsScreeningApprovedWithTheOriginalCommandIdSoTheSagaResumes() {
        Screened s = held("maker1");
        String holdId = holdIdFor(s.transferId());
        String checker = user("checker");

        as(checker, "CHECKER").body("{\"reason\":\"verified with customer\"}")
                .post("/api/v1/fraud/holds/{id}/release", holdId).then().statusCode(200)
                .body("status", equalTo("RELEASED")).body("resolvedBy", equalTo(checker))
                .body("resolution", equalTo("verified with customer"));

        // SEC-08: the decision is in the tamper-evident chain, the chain verifies, and the runtime role cannot rewrite it
        var chained = jdbc.queryForMap("SELECT * FROM audit_log WHERE resource_id = ? AND action = 'HOLD_RELEASED'", holdId);
        assertThat(chained.get("actor")).isEqualTo(checker);
        assertThat(chained.get("after_state").toString()).contains("RELEASED");
        as(user("ops"), "OPS").get("/api/v1/audit/verify").then().statusCode(200).body("valid", equalTo(true));
        as(checker, "CHECKER").get("/api/v1/audit/verify").then().statusCode(403);
        assertThat(org.assertj.core.api.Assertions.catchThrowable(
                () -> jdbc.update("UPDATE audit_log SET actor = 'mallory'"))).hasRootCauseMessage("ERROR: permission denied for table audit_log");

        List<EventEnvelope> replies = replies(s.transferId());
        assertThat(replies).extracting(EventEnvelope::type).containsExactly("ScreeningHeld", "ScreeningApproved");
        EventEnvelope approved = replies.get(1);
        // the orchestrator matches this on last_command_id and resumes at CAPTURE
        assertThat(approved.payload().get("commandId").asText()).isEqualTo(s.command().eventId().toString());
        assertThat(approved.payload().get("releasedBy").asText()).isEqualTo(checker);
        assertThat(approved.sagaId()).isEqualTo(s.command().sagaId());
        assertThat(approved.transferId()).isEqualTo(s.transferId());
        assertThat(approved.correlationId()).isEqualTo(s.command().correlationId());
        assertThat(approved.eventId()).isNotEqualTo(replies.get(0).eventId());

        assertThat(count("SELECT count(*) FROM decisions WHERE transfer_id = ?::uuid AND decision = 'APPROVED'",
                s.transferId())).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM beneficiaries WHERE debtor_account = ? AND creditor_account = ?",
                s.command().payload().get("debtorAccount").asText(),
                s.command().payload().get("creditorAccount").asText())).isEqualTo(1);
        assertThat(outbox(s.transferId(), Topics.FRAUD_HOLD_QUEUE)).extracting(EventEnvelope::type)
                .containsExactly("HoldOpened", "HoldReleased");
        as(checker, "CHECKER").get("/api/v1/fraud/holds").then().body("holdId", not(hasItem(holdId)));
        as(checker, "CHECKER").queryParam("status", "RELEASED").get("/api/v1/fraud/holds").then()
                .body("holdId", hasItem(holdId));
    }

    @Test
    void rejectEmitsScreeningRejectedAndLearnsNothingAboutTheBeneficiary() {
        Screened s = held("maker1");
        String holdId = holdIdFor(s.transferId());
        String checker = user("checker");

        as(checker, "CHECKER").post("/api/v1/fraud/holds/{id}/reject", holdId).then().statusCode(200)
                .body("status", equalTo("REJECTED"));

        EventEnvelope rejected = replies(s.transferId()).get(1);
        assertThat(rejected.type()).isEqualTo("ScreeningRejected");
        assertThat(rejected.payload().get("commandId").asText()).isEqualTo(s.command().eventId().toString());
        assertThat(rejected.payload().get("reason").asText()).isEqualTo("REJECTED_BY_CHECKER");
        assertThat(rejected.payload().get("rejectedBy").asText()).isEqualTo(checker);
        assertThat(count("SELECT count(*) FROM beneficiaries WHERE creditor_account = ?",
                s.command().payload().get("creditorAccount").asText())).isZero();
        assertThat(count("SELECT count(*) FROM decisions WHERE transfer_id = ?::uuid AND decision = 'REJECTED'",
                s.transferId())).isEqualTo(1);
    }

    @Test
    void theMakerCanNeverDecideTheirOwnHeldTransfer() {
        Screened s = held("maker1");
        String holdId = holdIdFor(s.transferId());

        for (String action : new String[] {"release", "reject"}) {
            as("maker1", "CHECKER").post("/api/v1/fraud/holds/{id}/" + action, holdId).then().statusCode(403)
                    .body("code", equalTo("MAKER_CHECKER_VIOLATION"));
            as("maker1", "OPS").post("/api/v1/fraud/holds/{id}/" + action, holdId).then().statusCode(403)
                    .body("code", equalTo("MAKER_CHECKER_VIOLATION"));
        }
        assertThat(status(holdId)).isEqualTo("OPEN");
        assertThat(replies(s.transferId())).hasSize(1);                         // nothing was emitted
    }

    @Test
    void onlyCheckersAndOpsMayDecide() {
        String holdId = holdIdFor(held("maker1").transferId());
        for (String role : new String[] {"MAKER", "ADMIN"}) {
            as(user("u"), role).post("/api/v1/fraud/holds/{id}/release", holdId).then().statusCode(403);
            as(user("u"), role).post("/api/v1/fraud/holds/{id}/reject", holdId).then().statusCode(403);
        }
        api().post("/api/v1/fraud/holds/{id}/release", holdId).then().statusCode(401);
        assertThat(status(holdId)).isEqualTo("OPEN");
    }

    @Test
    void aHoldIsDecidedOnlyOnce() {
        String holdId = holdIdFor(held("maker1").transferId());
        as(user("c1"), "CHECKER").post("/api/v1/fraud/holds/{id}/release", holdId).then().statusCode(200);
        as(user("c2"), "CHECKER").post("/api/v1/fraud/holds/{id}/release", holdId).then().statusCode(409)
                .body("code", equalTo("INVALID_STATE"));
        as(user("c2"), "CHECKER").post("/api/v1/fraud/holds/{id}/reject", holdId).then().statusCode(409);
        assertThat(status(holdId)).isEqualTo("RELEASED");
    }

    @Test
    void sixCheckersRacingToReleaseProduceExactlyOneApproval() throws Exception {
        Screened s = held("maker1");
        String holdId = holdIdFor(s.transferId());
        ExecutorService pool = Executors.newFixedThreadPool(6);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Response>> futures = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            String checker = user("checker");
            futures.add(pool.submit(() -> {
                go.await();
                return as(checker, "CHECKER").post("/api/v1/fraud/holds/{id}/release", holdId);
            }));
        }
        go.countDown();
        int ok = 0;
        int conflict = 0;
        for (Future<Response> f : futures) {
            int code = f.get().statusCode();
            ok += code == 200 ? 1 : 0;
            conflict += code == 409 ? 1 : 0;
        }
        pool.shutdown();
        assertThat(ok).isEqualTo(1);
        assertThat(conflict).isEqualTo(5);
        assertThat(replies(s.transferId())).extracting(EventEnvelope::type)
                .containsExactly("ScreeningHeld", "ScreeningApproved");
    }

    @Test
    void unknownAndMalformedIdsAndFiltersAreClientErrors() {
        held("maker1");                                                         // guarantees an OPEN hold exists
        as(user("c"), "CHECKER").post("/api/v1/fraud/holds/{id}/release", UUID.randomUUID()).then().statusCode(404);
        as(user("c"), "CHECKER").get("/api/v1/fraud/holds/{id}", UUID.randomUUID()).then().statusCode(404);
        as(user("c"), "CHECKER").post("/api/v1/fraud/holds/{id}/release", "nope").then().statusCode(400);
        as(user("c"), "CHECKER").queryParam("status", "WHATEVER").get("/api/v1/fraud/holds").then().statusCode(400);
        as(user("c"), "CHECKER").queryParam("size", 1).get("/api/v1/fraud/holds").then().statusCode(200)
                .body("$", hasSize(1));
    }
}
