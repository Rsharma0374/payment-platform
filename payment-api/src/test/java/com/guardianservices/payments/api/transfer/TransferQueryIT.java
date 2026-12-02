package com.guardianservices.payments.api.transfer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.hasItem;

import com.guardianservices.payments.api.support.PaymentApiTest;
import io.restassured.response.Response;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class TransferQueryIT extends PaymentApiTest {

    @Test
    void aMakerSeesTheirOwnTransfer() {
        String maker = user("maker");
        String id = newTransfer(maker, 4_200);
        as(maker, "MAKER").get("/api/v1/transfers/{id}", id).then().statusCode(200)
                .body("transferId", equalTo(id)).body("status", equalTo("ACCEPTED"))
                .body("instructedAmount.minorUnits", equalTo(4_200)).body("instructedAmount.currency", equalTo("INR"))
                .body("debtorAccount", equalTo("ACC-1001")).body("makerUserId", equalTo(maker));
    }

    @Test
    void aMakerCannotReadAnotherMakersTransferAndCannotTellItExists() {
        String owner = user("maker");
        String intruder = user("maker");
        String id = newTransfer(owner, 100);

        Response denied = as(intruder, "MAKER").get("/api/v1/transfers/{id}", id);
        Response missing = as(intruder, "MAKER").get("/api/v1/transfers/{id}", UUID.randomUUID());

        denied.then().statusCode(404).body("code", equalTo("NOT_FOUND"));
        assertThat(denied.path("detail").toString()).isEqualTo(missing.path("detail").toString());
        assertThat(denied.statusCode()).isEqualTo(missing.statusCode());
        assertThat(denied.path("detail").toString()).doesNotContain(id);
    }

    @Test
    void checkersAndOpsMayReadAnyTransferOtherRolesMayNot() {
        String id = newTransfer(user("maker"), 100);
        as(user("c"), "CHECKER").get("/api/v1/transfers/{id}", id).then().statusCode(200);
        as(user("o"), "OPS").get("/api/v1/transfers/{id}", id).then().statusCode(200);
        as(user("a"), "ADMIN").get("/api/v1/transfers/{id}", id).then().statusCode(403);
        as(user("n")).get("/api/v1/transfers/{id}", id).then().statusCode(403);
        api().get("/api/v1/transfers/{id}", id).then().statusCode(401);
    }

    @Test
    void listingIsScopedToTheCallerAndFiltersWork() {
        String m1 = user("maker");
        String m2 = user("maker");
        String a = newTransfer(m1, 100);
        String b = submit(m1, body(THRESHOLD)).then().extract().path("transferId");
        String c = newTransfer(m2, 100);

        as(m1, "MAKER").get("/api/v1/transfers").then().statusCode(200).body("items", hasSize(2))
                .body("items.transferId", hasItems(a, b)).body("items.transferId", not(hasItem(c)));
        as(m1, "MAKER").queryParam("status", "PENDING_APPROVAL").get("/api/v1/transfers").then()
                .body("items", hasSize(1)).body("items[0].transferId", equalTo(b));
        as(m1, "MAKER").queryParam("status", "COMPLETED").get("/api/v1/transfers").then().body("items", hasSize(0));

        String today = LocalDate.now(ZoneOffset.UTC).toString();
        as(m1, "MAKER").queryParam("from", today).queryParam("to", today).get("/api/v1/transfers").then()
                .body("items", hasSize(2));
        as(m1, "MAKER").queryParam("from", "2020-01-01").queryParam("to", "2020-12-31").get("/api/v1/transfers")
                .then().body("items", hasSize(0));
        as(m1, "MAKER").queryParam("size", 1).get("/api/v1/transfers").then().body("items", hasSize(1))
                .body("size", equalTo(1));
        as(m1, "MAKER").queryParam("size", 1).queryParam("page", 1).get("/api/v1/transfers").then()
                .body("items", hasSize(1)).body("page", equalTo(1));
        as(m1, "MAKER").queryParam("size", 100000).get("/api/v1/transfers").then().body("size", equalTo(200));

        as(user("c"), "CHECKER").queryParam("size", 200).get("/api/v1/transfers").then()
                .body("items.transferId", hasItems(a, b, c));
        as(user("o"), "OPS").queryParam("size", 200).get("/api/v1/transfers").then()
                .body("items.transferId", hasItems(a, b, c));
    }

    @Test
    void badFiltersAreRejected() {
        String m = user("maker");
        as(m, "MAKER").queryParam("status", "NOPE").get("/api/v1/transfers").then().statusCode(400)
                .body("code", equalTo("VALIDATION_FAILED"));
        as(m, "MAKER").queryParam("from", "2026-02-02").queryParam("to", "2026-01-01").get("/api/v1/transfers")
                .then().statusCode(400);
        as(m, "MAKER").queryParam("from", "yesterday").get("/api/v1/transfers").then().statusCode(400);
        as(m, "MAKER").queryParam("status", "x' OR '1'='1").get("/api/v1/transfers").then().statusCode(400);
    }
}
