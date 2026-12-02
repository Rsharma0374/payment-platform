package com.guardianservices.payments.fraud.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;

import com.fasterxml.jackson.databind.JsonNode;
import com.guardianservices.payments.common.events.EventEnvelope;
import com.guardianservices.payments.common.events.Topics;
import com.guardianservices.payments.fraud.rules.RuleDef;
import com.guardianservices.payments.fraud.rules.RuleRepository;
import com.guardianservices.payments.fraud.support.FraudIntegrationTest;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** Rules and the sanctions list change only with two different ADMINs, and every change keeps before/after. */
class AdminIT extends FraudIntegrationTest {

    @Autowired RuleRepository rules;

    private List<RuleDef> originals;

    /** Admin tests change shared rule rows; put every rule back so other tests see the seeded defaults. */
    @AfterEach
    void restoreRules() {
        if (originals != null) {
            originals.forEach(r -> rules.update(r.type(), r.params().toString(), r.action(), r.enabled(), r.priority(),
                    "restore"));
        }
    }

    private void remember() {
        originals = rules.findAllOrdered();
    }

    private String proposeRule(String admin, String body) {
        return as(admin, "ADMIN").body(body).post("/api/v1/fraud/admin/rule-changes").then().statusCode(202)
                .body("status", equalTo("PENDING")).extract().path("changeId");
    }

    private static String singleAmount(long threshold, String reason) {
        return "{\"ruleType\":\"SINGLE_AMOUNT\",\"params\":{\"thresholdMinor\":" + threshold + "},\"reason\":\""
                + reason + "\"}";
    }

    // ---------------------------------------------------------------- four-eyes on rules

    @Test
    void aRuleChangeTakesEffectOnlyAfterADifferentAdminApprovesIt() {
        remember();
        String a1 = user("admin");
        String a2 = user("admin");
        long version = rules.findByType("SINGLE_AMOUNT").orElseThrow().version();
        String id = proposeRule(a1, singleAmount(50_000, "tighten after incident 42"));

        // proposed but not applied: a 60,000-paise transfer is still fine
        String debtor = account();
        String creditor = account();
        screen(debtor, creditor, 5_000);                                            // makes the creditor known
        assertThat(screen(debtor, creditor, 60_000).reply().type()).isEqualTo("ScreeningApproved");

        as(a1, "ADMIN").post("/api/v1/fraud/admin/changes/{id}/approve", id).then().statusCode(403)
                .body("code", equalTo("MAKER_CHECKER_VIOLATION"));
        assertThat(rules.findByType("SINGLE_AMOUNT").orElseThrow().version()).isEqualTo(version);

        as(a2, "ADMIN").post("/api/v1/fraud/admin/changes/{id}/approve", id).then().statusCode(200)
                .body("status", equalTo("APPLIED")).body("decidedBy", equalTo(a2)).body("requestedBy", equalTo(a1))
                .body("before.params.thresholdMinor", equalTo(100_000_000))
                .body("after.params.thresholdMinor", equalTo(50_000)).body("after.version", equalTo((int) version + 1));

        RuleDef now = rules.findByType("SINGLE_AMOUNT").orElseThrow();
        assertThat(now.params().get("thresholdMinor").asLong()).isEqualTo(50_000);
        assertThat(now.version()).isEqualTo(version + 1);
        assertThat(jdbc.queryForObject("SELECT updated_by FROM rules WHERE type = 'SINGLE_AMOUNT'", String.class))
                .isEqualTo(a1 + "+" + a2);
        // and the engine reads it live: the same transfer is now held
        Screened held = screen(debtor, creditor, 60_000);
        assertThat(held.reply().type()).isEqualTo("ScreeningHeld");
        assertThat(held.reply().payload().get("reasons")).extracting(JsonNode::asText).contains("SINGLE_AMOUNT");
    }

    @Test
    void theAuditTrailKeepsWhoWhatBeforeAndAfter() {
        remember();
        String a1 = user("admin");
        String a2 = user("admin");
        String id = proposeRule(a1, "{\"ruleType\":\"VELOCITY_COUNT\",\"params\":{\"maxCount\":9},\"enabled\":false,"
                + "\"priority\":35,\"action\":\"REJECT\",\"reason\":\"experiment\"}");
        as(a2, "ADMIN").post("/api/v1/fraud/admin/changes/{id}/approve", id).then().statusCode(200);

        var row = jdbc.queryForMap("SELECT * FROM admin_changes WHERE change_id = ?::uuid", id);
        assertThat(row.get("target")).isEqualTo("RULE");
        assertThat(row.get("subject")).isEqualTo("VELOCITY_COUNT");
        assertThat(row.get("requested_by")).isEqualTo(a1);
        assertThat(row.get("decided_by")).isEqualTo(a2);
        assertThat(row.get("reason")).isEqualTo("experiment");
        assertThat(row.get("decided_at")).isNotNull();
        assertThat(json(row.get("before_state").toString()).get("params").get("maxCount").asInt()).isEqualTo(5);
        JsonNode after = json(row.get("after_state").toString());
        assertThat(after.get("params").get("maxCount").asInt()).isEqualTo(9);
        assertThat(after.get("enabled").asBoolean()).isFalse();
        assertThat(after.get("action").asText()).isEqualTo("REJECT");
        assertThat(after.get("priority").asInt()).isEqualTo(35);

        List<EventEnvelope> audit = outbox(id, Topics.AUDIT).stream()
                .filter(e -> e.type().startsWith("AdminChange")).toList();      // (the chained AuditRecorded is separate)
        assertThat(audit).hasSize(1);
        assertThat(audit.get(0).type()).isEqualTo("AdminChangeApplied");
        assertThat(audit.get(0).payload().get("requestedBy").asText()).isEqualTo(a1);
        assertThat(audit.get(0).payload().get("decidedBy").asText()).isEqualTo(a2);
        assertThat(audit.get(0).payload().get("before").get("params").get("maxCount").asInt()).isEqualTo(5);
        assertThat(audit.get(0).payload().get("after").get("params").get("maxCount").asInt()).isEqualTo(9);
        as(a1, "ADMIN").get("/api/v1/fraud/admin/changes").then().statusCode(200).body("changeId", hasItem(id));

        // SEC-08: the same decision is in the tamper-evident chain with who / before / after
        var chained = jdbc.queryForMap("SELECT * FROM audit_log WHERE resource_id = ? AND action = 'ADMIN_CHANGE_APPLIED'", id);
        assertThat(chained.get("actor")).isEqualTo(a2);
        assertThat(json(chained.get("before_state").toString()).get("params").get("maxCount").asInt()).isEqualTo(5);
        assertThat(json(chained.get("after_state").toString()).get("params").get("maxCount").asInt()).isEqualTo(9);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE resource_id = ? AND action = 'ADMIN_CHANGE_PROPOSED'",
                Integer.class, id)).isEqualTo(1);
    }

    @Test
    void theDatabaseItselfRefusesASelfApprovedChange() {
        remember();
        String a1 = user("admin");
        String id = proposeRule(a1, singleAmount(77_000_000, "x"));
        assertThatThrownBy(() -> jdbc.update("UPDATE admin_changes SET status = 'APPLIED', decided_by = requested_by "
                + "WHERE change_id = ?::uuid", id)).hasMessageContaining("admin_changes_two_people");
    }

    @Test
    void aRejectedChangeChangesNothingAndANewProposalIsNeededAfterAConflict() {
        remember();
        String a1 = user("admin");
        String a2 = user("admin");
        long version = rules.findByType("SINGLE_AMOUNT").orElseThrow().version();

        String rejected = proposeRule(a1, singleAmount(1_000, "no"));
        as(a2, "ADMIN").post("/api/v1/fraud/admin/changes/{id}/reject", rejected).then().statusCode(200)
                .body("status", equalTo("REJECTED")).body("decidedBy", equalTo(a2));
        assertThat(rules.findByType("SINGLE_AMOUNT").orElseThrow().version()).isEqualTo(version);
        assertThat(outbox(rejected, Topics.AUDIT).stream().map(EventEnvelope::type)).contains("AdminChangeRejected");
        assertThat(jdbc.queryForObject("SELECT actor FROM audit_log WHERE resource_id = ? AND action = 'ADMIN_CHANGE_REJECTED'",
                String.class, rejected)).isEqualTo(a2);
        as(a1, "ADMIN").post("/api/v1/fraud/admin/changes/{id}/reject", rejected).then().statusCode(403);   // own request
        as(a2, "ADMIN").post("/api/v1/fraud/admin/changes/{id}/approve", rejected).then().statusCode(409)
                .body("code", equalTo("INVALID_STATE"));

        // two proposals on the same base version: the second one is stale once the first is applied
        String first = proposeRule(a1, singleAmount(90_000_000, "first"));
        String second = proposeRule(a1, singleAmount(80_000_000, "second"));
        as(a2, "ADMIN").post("/api/v1/fraud/admin/changes/{id}/approve", first).then().statusCode(200);
        as(a2, "ADMIN").post("/api/v1/fraud/admin/changes/{id}/approve", second).then().statusCode(409)
                .body("code", equalTo("CONFLICT"));
        assertThat(rules.findByType("SINGLE_AMOUNT").orElseThrow().params().get("thresholdMinor").asLong())
                .isEqualTo(90_000_000);
    }

    @Test
    void invalidProposalsAreRejectedBeforeAnythingIsStored() {
        int before = count("SELECT count(*) FROM admin_changes");
        String[] bad = {
                "{\"ruleType\":\"NOPE\",\"params\":{},\"reason\":\"r\"}",
                "{\"ruleType\":\"SINGLE_AMOUNT\",\"params\":{\"thresholdMinor\":-5},\"reason\":\"r\"}",
                "{\"ruleType\":\"SINGLE_AMOUNT\",\"params\":{\"thresholdMinor\":1.5},\"reason\":\"r\"}",
                "{\"ruleType\":\"SINGLE_AMOUNT\",\"params\":{\"thresholdMinor\":\"9\"},\"reason\":\"r\"}",
                "{\"ruleType\":\"SINGLE_AMOUNT\",\"params\":{\"thresholdMinor\":9,\"evil\":1},\"reason\":\"r\"}",
                "{\"ruleType\":\"SINGLE_AMOUNT\",\"params\":{},\"reason\":\"r\"}",
                "{\"ruleType\":\"SANCTIONS\",\"params\":{\"threshold\":0.1},\"reason\":\"r\"}",
                "{\"ruleType\":\"SINGLE_AMOUNT\",\"action\":\"DELETE\",\"reason\":\"r\"}",
                "{\"ruleType\":\"SINGLE_AMOUNT\",\"priority\":0,\"reason\":\"r\"}",
                "{\"ruleType\":\"SINGLE_AMOUNT\",\"priority\":1001,\"reason\":\"r\"}",
                "{\"ruleType\":\"SINGLE_AMOUNT\",\"reason\":\"nothing to change\"}",
                "{\"ruleType\":\"SINGLE_AMOUNT\",\"enabled\":false,\"reason\":\"\"}",
                "{\"ruleType\":\"SINGLE_AMOUNT\",\"enabled\":false}",
                "{\"ruleType\":\"single_amount\",\"enabled\":false,\"reason\":\"r\"}",
                "{\"ruleType\":\"SINGLE_AMOUNT\",\"enabled\":false,\"reason\":\"r\",\"admin\":true}"};
        for (String json : bad) {
            int status = as(user("admin"), "ADMIN").body(json).post("/api/v1/fraud/admin/rule-changes").statusCode();
            assertThat(status).as(json).isIn(400, 404);
        }
        assertThat(count("SELECT count(*) FROM admin_changes")).isEqualTo(before);
    }

    // ---------------------------------------------------------------- sanctions list

    @Test
    void anAddedSanctionRejectsTransfersOnlyAfterSecondApprovalAndRemovalLiftsIt() {
        String a1 = user("admin");
        String a2 = user("admin");
        String creditor = account();

        String add = as(a1, "ADMIN").body("{\"operation\":\"ADD\",\"accountRef\":\"" + creditor + "\","
                + "\"name\":\"Acme Shell Co\",\"reason\":\"OFAC update\"}").post("/api/v1/fraud/admin/sanction-changes")
                .then().statusCode(202).body("status", equalTo("PENDING")).extract().path("changeId");
        assertThat(screen(account(), creditor, 5_000).reply().type()).isEqualTo("ScreeningApproved");   // not yet

        as(a1, "ADMIN").post("/api/v1/fraud/admin/changes/{id}/approve", add).then().statusCode(403);
        as(a2, "ADMIN").post("/api/v1/fraud/admin/changes/{id}/approve", add).then().statusCode(200)
                .body("status", equalTo("APPLIED")).body("after.accountRef", equalTo(creditor));
        assertThat(screen(account(), creditor, 5_000).reply().type()).isEqualTo("ScreeningRejected");
        long entryId = jdbc.queryForObject("SELECT id FROM sanctions_list WHERE account_ref = ?", Long.class, creditor);
        assertThat(jdbc.queryForObject("SELECT added_by FROM sanctions_list WHERE id = ?", String.class, entryId))
                .isEqualTo(a1 + "+" + a2);

        String remove = as(a1, "ADMIN").body("{\"operation\":\"REMOVE\",\"id\":" + entryId + ",\"reason\":\"delisted\"}")
                .post("/api/v1/fraud/admin/sanction-changes").then().statusCode(202).extract().path("changeId");
        assertThat(screen(account(), creditor, 5_000).reply().type()).isEqualTo("ScreeningRejected");  // until approved
        as(a2, "ADMIN").post("/api/v1/fraud/admin/changes/{id}/approve", remove).then().statusCode(200)
                .body("before.active", equalTo(true)).body("after.active", equalTo(false));
        assertThat(screen(account(), creditor, 5_000).reply().type()).isEqualTo("ScreeningApproved");
        // soft delete: the entry and its history are still there
        assertThat(count("SELECT count(*) FROM sanctions_list WHERE id = ? AND active = false", entryId)).isEqualTo(1);
        as(a1, "ADMIN").get("/api/v1/fraud/admin/sanctions").then().statusCode(200);
    }

    @Test
    void invalidSanctionProposalsAreRejected() {
        String a = user("admin");
        String[] bad = {
                "{\"operation\":\"ADD\",\"reason\":\"r\"}",
                "{\"operation\":\"ADD\",\"accountRef\":\"nope\",\"reason\":\"r\"}",
                "{\"operation\":\"ADD\",\"name\":\"x\"}",
                "{\"operation\":\"REMOVE\",\"reason\":\"r\"}",
                "{\"operation\":\"REMOVE\",\"id\":99999999,\"reason\":\"r\"}",
                "{\"operation\":\"UPSERT\",\"name\":\"x\",\"reason\":\"r\"}",
                "{\"operation\":\"ADD\",\"name\":\"x\",\"reason\":\"r\",\"extra\":1}"};
        for (String json : bad) {
            int status = as(a, "ADMIN").body(json).post("/api/v1/fraud/admin/sanction-changes").statusCode();
            assertThat(status).as(json).isIn(400, 404);
        }
        // removing an already-inactive entry
        long id = jdbc.queryForObject("INSERT INTO sanctions_list (name, account_ref, active, added_by) "
                + "VALUES ('old', NULL, false, 't') RETURNING id", Long.class);
        as(a, "ADMIN").body("{\"operation\":\"REMOVE\",\"id\":" + id + ",\"reason\":\"r\"}")
                .post("/api/v1/fraud/admin/sanction-changes").then().statusCode(409);
    }

    // ---------------------------------------------------------------- who may do what

    @Test
    void onlyAdminsMayProposeOrDecideAndOpsMayReadTheRules() {
        remember();
        String id = proposeRule(user("admin"), singleAmount(95_000_000, "x"));
        for (String role : new String[] {"MAKER", "CHECKER", "OPS"}) {
            String u = user("u");
            as(u, role).body(singleAmount(1, "x")).post("/api/v1/fraud/admin/rule-changes").then().statusCode(403);
            as(u, role).body("{\"operation\":\"ADD\",\"name\":\"x\",\"reason\":\"r\"}")
                    .post("/api/v1/fraud/admin/sanction-changes").then().statusCode(403);
            as(u, role).post("/api/v1/fraud/admin/changes/{id}/approve", id).then().statusCode(403);
            as(u, role).post("/api/v1/fraud/admin/changes/{id}/reject", id).then().statusCode(403);
            as(u, role).get("/api/v1/fraud/admin/changes").then().statusCode(403);
        }
        as(user("o"), "OPS").get("/api/v1/fraud/admin/rules").then().statusCode(200)
                .body("type", hasItem("SANCTIONS")).body("type", hasItem("NEW_BENEFICIARY_HIGH_VALUE"));
        as(user("o"), "OPS").get("/api/v1/fraud/admin/sanctions").then().statusCode(200);
        as(user("m"), "MAKER").get("/api/v1/fraud/admin/rules").then().statusCode(403);
        api().get("/api/v1/fraud/admin/rules").then().statusCode(401);
        as(user("a"), "ADMIN").post("/api/v1/fraud/admin/changes/{id}/approve", UUID.randomUUID()).then()
                .statusCode(404);
        as(user("a"), "ADMIN").queryParam("status", "BOGUS").get("/api/v1/fraud/admin/changes").then().statusCode(400);
    }

    @Test
    void theSeededRulesMatchTheArchitectureTable() {
        List<RuleDef> all = rules.findAllOrdered();
        assertThat(all).extracting(RuleDef::type).containsExactly("SANCTIONS", "SINGLE_AMOUNT", "VELOCITY_COUNT",
                "VELOCITY_AMOUNT", "NEW_BENEFICIARY_HIGH_VALUE");
        assertThat(all).allSatisfy(r -> assertThat(r.enabled()).isTrue());
        assertThat(rules.findByType("SANCTIONS").orElseThrow().action().name()).isEqualTo("REJECT");
        assertThat(rules.findByType("SANCTIONS").orElseThrow().params().get("threshold").asDouble()).isEqualTo(0.92);
        assertThat(rules.findByType("VELOCITY_COUNT").orElseThrow().params().get("maxCount").asInt()).isEqualTo(5);
        assertThat(rules.findByType("VELOCITY_AMOUNT").orElseThrow().params().get("maxAmountMinor").asLong())
                .isEqualTo(50_000_000L);                                            // INR 5,00,000
        assertThat(rules.findByType("SINGLE_AMOUNT").orElseThrow().params().get("thresholdMinor").asLong())
                .isEqualTo(100_000_000L);                                           // INR 10,00,000
        assertThat(rules.findByType("NEW_BENEFICIARY_HIGH_VALUE").orElseThrow().params().get("thresholdMinor").asLong())
                .isEqualTo(10_000_000L);                                            // INR 1,00,000
        all.stream().filter(r -> !r.type().equals("SANCTIONS"))
                .forEach(r -> assertThat(r.action().name()).as(r.type()).isEqualTo("HOLD"));
    }
}
