package com.guardianservices.payments.api.transfer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;

import com.fasterxml.jackson.databind.JsonNode;
import com.guardianservices.payments.api.support.PaymentApiTest;
import com.guardianservices.payments.api.support.TestEnv;
import io.restassured.response.Response;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class TransferSubmitIT extends PaymentApiTest {

    @Test
    void belowThresholdIsAcceptedAndEmitsExactlyOneTransferAcceptedEvent() {
        String maker = user("maker");
        Response res = submit(maker, body("E2E-ABC-1", 250_000));

        res.then().statusCode(202).body("status", equalTo("ACCEPTED")).body("transferId", notNullValue())
                .header("Location", containsString("/api/v1/transfers/")).header("X-Correlation-Id", notNullValue());
        assertThat(res.header("Idempotent-Replay")).isNull();
        String id = res.path("transferId");

        List<JsonNode> events = events(id);
        assertThat(events).hasSize(1);
        JsonNode e = events.get(0);
        assertThat(e.get("type").asText()).isEqualTo("TransferAccepted");
        assertThat(e.get("producer").asText()).isEqualTo("payment-api");
        assertThat(e.get("transferId").asText()).isEqualTo(id);
        JsonNode p = e.get("payload");
        assertThat(p.get("amountMinor").asLong()).isEqualTo(250_000);
        assertThat(p.get("currency").asText()).isEqualTo("INR");
        assertThat(p.get("debtorAccount").asText()).isEqualTo("ACC-1001");
        assertThat(p.get("makerUserId").asText()).isEqualTo(maker);
        assertThat(p.get("ownerCheck").asText()).isEqualTo("ENFORCE");

        assertThat(count("SELECT count(*) FROM audit_log WHERE resource_id = ? AND action = 'TRANSFER_SUBMITTED'",
                id)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT expires_at IS NULL FROM transfers WHERE transfer_id = ?::uuid",
                Boolean.class, id)).isTrue();
    }

    @Test
    void atOrAboveTheThresholdWaitsForApprovalAndEmitsNoEvent() {
        String maker = user("maker");
        String atThreshold = submit(maker, body(THRESHOLD)).then().statusCode(202)
                .body("status", equalTo("PENDING_APPROVAL")).extract().path("transferId");
        String justBelow = submit(maker, body(THRESHOLD - 1)).then().statusCode(202)
                .body("status", equalTo("ACCEPTED")).extract().path("transferId");

        assertThat(events(atThreshold)).isEmpty();
        assertThat(events(justBelow)).hasSize(1);
        assertThat(jdbc.queryForObject("SELECT expires_at > now() + interval '23 hours' FROM transfers "
                + "WHERE transfer_id = ?::uuid", Boolean.class, atThreshold)).isTrue();
    }

    @Test
    void opsInitiatedTransfersSkipTheLedgerOwnershipCheck() {
        String ops = user("ops");
        String id = as(ops, "OPS").header("Idempotency-Key", UUID.randomUUID().toString()).body(body(100))
                .post("/api/v1/transfers").then().statusCode(202).extract().path("transferId");
        assertThat(events(id).get(0).get("payload").get("ownerCheck").asText()).isEqualTo("SKIP");
    }

    static List<Map<String, Object>> invalidBodies() {
        PaymentApiTestBodies b = new PaymentApiTestBodies();
        return List.of(
                b.with("endToEndId", ""), b.with("endToEndId", "has space"), b.with("endToEndId", "x".repeat(36)),
                b.with("debtorAccount", "ACC-12"), b.with("debtorAccount", "acc-12345"),
                b.with("debtorAccount", "ACC-1' OR '1'='1"), b.with("creditorAccount", "12345678"),
                b.with("creditorAccount", "ACC-1001"),                       // same as debtor
                b.with("instructedAmount", Map.of("minorUnits", 0, "currency", "INR")),
                b.with("instructedAmount", Map.of("minorUnits", -5, "currency", "INR")),
                b.with("instructedAmount", Map.of("minorUnits", 1_000_000_000_000_000L, "currency", "INR")),
                b.with("instructedAmount", Map.of("minorUnits", 100, "currency", "inr")),
                b.with("instructedAmount", Map.of("minorUnits", 100, "currency", "ZZZ")),
                b.with("instructedAmount", Map.of("minorUnits", 100)),
                b.with("instructedAmount", Map.of("minorUnits", 100.5, "currency", "INR")),   // no floating point
                b.with("instructedAmount", Map.of("minorUnits", 100.0, "currency", "INR")),   // not even 100.0
                b.with("instructedAmount", Map.of("minorUnits", "100", "currency", "INR")),   // no string coercion
                b.with("instructedAmount", Map.of("minorUnits", true, "currency", "INR")),
                b.with("instructedAmount", Map.of("minorUnits", 100, "currency", "INR", "extra", 1)),
                b.with("remittanceInfo", "r".repeat(141)),
                b.without("endToEndId"), b.without("instructedAmount"), b.without("debtorAccount"),
                b.with("surprise", "unknown property must be rejected"));
    }

    /** Builds variations of a valid body. */
    static final class PaymentApiTestBodies {
        Map<String, Object> with(String field, Object value) {
            Map<String, Object> m = new java.util.LinkedHashMap<>(valid());
            m.put(field, value);
            return m;
        }

        Map<String, Object> without(String field) {
            Map<String, Object> m = new java.util.LinkedHashMap<>(valid());
            m.remove(field);
            return m;
        }

        static Map<String, Object> valid() {
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("endToEndId", "E2E-VALID-1");
            m.put("debtorAccount", "ACC-1001");
            m.put("creditorAccount", "ACC-1002");
            m.put("instructedAmount", Map.of("minorUnits", 100, "currency", "INR"));
            m.put("remittanceInfo", "ok");
            return m;
        }
    }

    @ParameterizedTest
    @MethodSource("invalidBodies")
    void invalidRequestsAreRejectedWithProblemDetailsAndCreateNothing(Map<String, Object> invalid) {
        String maker = user("maker");
        int before = count("SELECT count(*) FROM transfers WHERE maker_user_id = ?", maker);

        submit(maker, invalid).then().statusCode(400).body("code", equalTo("VALIDATION_FAILED"))
                .body("type", containsString("validation-failed"));

        assertThat(count("SELECT count(*) FROM transfers WHERE maker_user_id = ?", maker)).isEqualTo(before);
        assertThat(count("SELECT count(*) FROM idempotency_keys WHERE user_id = ?", maker)).isZero();
    }

    @Test
    void theIdempotencyKeyIsMandatoryAndMustBeAUuid() {
        String maker = user("maker");
        as(maker, "MAKER").body(body(100)).post("/api/v1/transfers").then().statusCode(400)
                .body("code", equalTo("IDEMPOTENCY_KEY_REQUIRED"));
        as(maker, "MAKER").header("Idempotency-Key", "not-a-uuid").body(body(100)).post("/api/v1/transfers")
                .then().statusCode(400).body("code", equalTo("IDEMPOTENCY_KEY_REQUIRED"));
        as(maker, "MAKER").header("Idempotency-Key", "").body(body(100)).post("/api/v1/transfers")
                .then().statusCode(400).body("code", equalTo("IDEMPOTENCY_KEY_REQUIRED"));
        assertThat(count("SELECT count(*) FROM transfers WHERE maker_user_id = ?", maker)).isZero();
    }

    @Test
    void malformedJsonAndWrongContentTypeAreClientErrorsWithoutLeakingInternals() {
        String maker = user("maker");
        Response bad = as(maker, "MAKER").header("Idempotency-Key", UUID.randomUUID().toString())
                .body("{not json").post("/api/v1/transfers");
        bad.then().statusCode(400);
        assertThat(bad.asString()).doesNotContain("Exception").doesNotContain("com.fasterxml")
                .doesNotContain("at com.");
        as(maker, "MAKER").contentType("text/plain").header("Idempotency-Key", UUID.randomUUID().toString())
                .body("hello").post("/api/v1/transfers").then().statusCode(415);
    }

    @Test
    void anEndToEndIdCanBeUsedOnlyOncePerMakerEvenWithAFreshKey() {
        String maker = user("maker");
        Map<String, Object> b = body("E2E-DUP-" + UUID.randomUUID().toString().substring(0, 8), 100);
        submit(maker, b).then().statusCode(202);
        submit(maker, b).then().statusCode(409).body("code", equalTo("CONFLICT"));
        submit(user("maker"), b).then().statusCode(202);     // a different maker may reuse the reference
        assertThat(count("SELECT count(*) FROM transfers WHERE maker_user_id = ?", maker)).isEqualTo(1);
    }

    // ---------------------------------------------------------------- authentication + authorization

    @Test
    void everyKindOfBadTokenIsRejectedWith401() {
        Map<String, String> bad = new java.util.LinkedHashMap<>();
        bad.put("expired", TestEnv.token("m1").roles("MAKER").expiresIn(Duration.ofMinutes(-5)).build());
        bad.put("other product", TestEnv.token("m1").roles("MAKER").product("uam").build());
        bad.put("missing product", TestEnv.token("m1").roles("MAKER").product("").build());
        bad.put("wrong issuer", TestEnv.token("m1").roles("MAKER").issuer("evil.example.com").build());
        bad.put("forged signature", TestEnv.token("m1").roles("MAKER").forged().build());
        bad.put("no roles claim", TestEnv.token("m1").withoutRoles().build());
        bad.put("alg none", TestEnv.unsignedToken("m1", "MAKER"));
        bad.put("garbage", "not.a.jwt");
        bad.forEach((name, token) -> {
            Response res = api().auth().oauth2(token).header("Idempotency-Key", UUID.randomUUID().toString())
                    .body(body(100)).post("/api/v1/transfers");
            assertThat(res.statusCode()).as(name).isEqualTo(401);
            assertThat(res.path("code").toString()).as(name).isEqualTo("UNAUTHENTICATED");
        });
    }

    @Test
    void noTokenAndATokenInTheQueryStringAreRejected() {
        api().header("Idempotency-Key", UUID.randomUUID().toString()).body(body(100)).post("/api/v1/transfers")
                .then().statusCode(401);
        api().header("Idempotency-Key", UUID.randomUUID().toString()).body(body(100))
                .post("/api/v1/transfers?access_token=" + TestEnv.token("m1", "MAKER")).then().statusCode(401);
        api().get("/api/v1/transfers?access_token=" + TestEnv.token("m1", "MAKER")).then().statusCode(401);
    }

    @Test
    void onlyMakersAndOpsMaySubmit() {
        for (String role : new String[] {"CHECKER", "ADMIN"}) {
            as(user("u"), role).header("Idempotency-Key", UUID.randomUUID().toString()).body(body(100))
                    .post("/api/v1/transfers").then().statusCode(403).body("code", equalTo("FORBIDDEN"));
        }
        as(user("u")).header("Idempotency-Key", UUID.randomUUID().toString()).body(body(100))
                .post("/api/v1/transfers").then().statusCode(403);
    }

    @Test
    void submissionIsAuditedAndTheChainStaysValid() {
        newTransfer(user("maker"), 100);
        as(user("ops"), "OPS").get("/api/v1/audit/verify").then().statusCode(200).body("valid", equalTo(true));
    }
}
