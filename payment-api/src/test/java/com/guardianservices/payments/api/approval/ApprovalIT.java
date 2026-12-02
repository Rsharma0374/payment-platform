package com.guardianservices.payments.api.approval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;

import com.guardianservices.payments.api.approval.service.ApprovalService;
import com.guardianservices.payments.api.support.PaymentApiTest;
import com.guardianservices.payments.api.support.TestEnv;
import io.restassured.response.Response;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class ApprovalIT extends PaymentApiTest {

    @Autowired ApprovalService approvals;

    private String pending(String maker) {
        return submit(maker, body(THRESHOLD)).then().statusCode(202).body("status", equalTo("PENDING_APPROVAL"))
                .extract().path("transferId");
    }

    private String status(String id) {
        return jdbc.queryForObject("SELECT status FROM transfers WHERE transfer_id = ?::uuid", String.class, id);
    }

    @Test
    void aDifferentCheckerApprovesAtomicallyWritingApprovalStatusAuditAndTheEvent() {
        String maker = user("maker");
        String checker = user("checker");
        String id = pending(maker);
        assertThat(events(id)).isEmpty();

        as(checker, "CHECKER").post("/api/v1/transfers/{id}/approve", id).then().statusCode(200)
                .body("status", equalTo("ACCEPTED"));

        assertThat(status(id)).isEqualTo("ACCEPTED");
        assertThat(count("SELECT count(*) FROM approvals WHERE transfer_id = ?::uuid AND checker_user_id = ? "
                + "AND decision = 'APPROVED'", id, checker)).isEqualTo(1);
        assertThat(events(id)).hasSize(1);
        assertThat(events(id).get(0).get("payload").get("approvedBy").asText()).isEqualTo(checker);
        assertThat(events(id).get(0).get("payload").get("makerUserId").asText()).isEqualTo(maker);
        assertThat(count("SELECT count(*) FROM audit_log WHERE resource_id = ? AND action = 'TRANSFER_APPROVED' "
                + "AND actor = ?", id, checker)).isEqualTo(1);
    }

    @Test
    void theMakerCanNeverApproveOrRejectTheirOwnTransferEvenWithTheCheckerRole() {
        String maker = user("maker");
        String id = pending(maker);

        // same token subject, both roles: the check is on `sub`, not on role or display name
        as(maker, "MAKER", "CHECKER").post("/api/v1/transfers/{id}/approve", id).then().statusCode(403)
                .body("code", equalTo("MAKER_CHECKER_VIOLATION"));
        as(maker, "MAKER", "CHECKER").post("/api/v1/transfers/{id}/reject", id).then().statusCode(403)
                .body("code", equalTo("MAKER_CHECKER_VIOLATION"));

        assertThat(status(id)).isEqualTo("PENDING_APPROVAL");
        assertThat(count("SELECT count(*) FROM approvals WHERE transfer_id = ?::uuid", id)).isZero();
        assertThat(events(id)).isEmpty();
    }

    @Test
    void onlyCheckersMayDecide() {
        String id = pending(user("maker"));
        for (String role : new String[] {"MAKER", "OPS", "ADMIN"}) {
            as(user("u"), role).post("/api/v1/transfers/{id}/approve", id).then().statusCode(403)
                    .body("code", equalTo("FORBIDDEN"));
            as(user("u"), role).post("/api/v1/transfers/{id}/reject", id).then().statusCode(403);
        }
        api().post("/api/v1/transfers/{id}/approve", id).then().statusCode(401);
        assertThat(status(id)).isEqualTo("PENDING_APPROVAL");
    }

    @Test
    void rejectingRecordsTheReasonEmitsNoEventAndCannotBeUndone() {
        String id = pending(user("maker"));
        String checker = user("checker");

        as(checker, "CHECKER").body("{\"reason\":\"beneficiary not verified\"}").post("/api/v1/transfers/{id}/reject", id)
                .then().statusCode(200).body("status", equalTo("REJECTED"))
                .body("statusReason", equalTo("beneficiary not verified"));

        assertThat(events(id)).isEmpty();
        assertThat(count("SELECT count(*) FROM approvals WHERE transfer_id = ?::uuid AND decision = 'REJECTED'", id))
                .isEqualTo(1);
        as(user("checker"), "CHECKER").post("/api/v1/transfers/{id}/approve", id).then().statusCode(409)
                .body("code", equalTo("INVALID_STATE"));
        // a bodyless reject is also fine
        as(checker, "CHECKER").post("/api/v1/transfers/{id}/reject", pending(user("maker"))).then().statusCode(200);
    }

    @Test
    void aTransferCanBeDecidedOnlyOnceAndOnlyWhilePending() {
        String maker = user("maker");
        String id = pending(maker);
        as(user("c1"), "CHECKER").post("/api/v1/transfers/{id}/approve", id).then().statusCode(200);
        as(user("c2"), "CHECKER").post("/api/v1/transfers/{id}/approve", id).then().statusCode(409)
                .body("code", equalTo("INVALID_STATE"));
        as(user("c2"), "CHECKER").post("/api/v1/transfers/{id}/reject", id).then().statusCode(409);

        String small = newTransfer(maker, 100);                       // auto-accepted: nothing to approve
        as(user("c1"), "CHECKER").post("/api/v1/transfers/{id}/approve", small).then().statusCode(409);

        as(user("c1"), "CHECKER").post("/api/v1/transfers/{id}/approve", UUID.randomUUID()).then().statusCode(404);
        as(user("c1"), "CHECKER").post("/api/v1/transfers/{id}/approve", "not-a-uuid").then().statusCode(400);
        assertThat(events(id)).hasSize(1);
    }

    @Test
    void twoCheckersRacingToApproveProduceExactlyOneApprovalAndOneEvent() throws Exception {
        String id = pending(user("maker"));
        ExecutorService pool = Executors.newFixedThreadPool(6);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Response>> futures = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            String checker = user("checker");
            futures.add(pool.submit(() -> {
                go.await();
                return as(checker, "CHECKER").post("/api/v1/transfers/{id}/approve", id);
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
        assertThat(count("SELECT count(*) FROM approvals WHERE transfer_id = ?::uuid", id)).isEqualTo(1);
        assertThat(events(id)).hasSize(1);
    }

    @Test
    void pendingApprovalsExpireAndAnExpiredTransferCannotBeApproved() {
        String id = pending(user("maker"));
        jdbc.update("UPDATE transfers SET expires_at = now() - interval '1 minute' WHERE transfer_id = ?::uuid", id);

        // even before the job runs, an elapsed window blocks approval
        as(user("c1"), "CHECKER").post("/api/v1/transfers/{id}/approve", id).then().statusCode(409)
                .body("code", equalTo("INVALID_STATE"));
        assertThat(status(id)).isEqualTo("PENDING_APPROVAL");

        assertThat(approvals.expirePending()).isGreaterThanOrEqualTo(1);

        assertThat(status(id)).isEqualTo("EXPIRED");
        assertThat(events(id)).isEmpty();
        assertThat(count("SELECT count(*) FROM audit_log WHERE resource_id = ? AND action = 'TRANSFER_EXPIRED'", id))
                .isEqualTo(1);
        as(user("c1"), "CHECKER").post("/api/v1/transfers/{id}/approve", id).then().statusCode(409);
        assertThat(approvals.expirePending()).isZero();                 // idempotent: nothing left to expire
        as(user("ops"), "OPS").get("/api/v1/transfers/{id}", id).then().body("status", equalTo("EXPIRED"));
    }

    @Test
    void tokensForTheWrongProductCannotApprove() {
        String id = pending(user("maker"));
        api().auth().oauth2(TestEnv.token("c1").roles("CHECKER").product("uam").build())
                .post("/api/v1/transfers/{id}/approve", id).then().statusCode(401);
        assertThat(status(id)).isEqualTo("PENDING_APPROVAL");
        assertThat(UUID.fromString(id)).isNotNull();
    }
}
