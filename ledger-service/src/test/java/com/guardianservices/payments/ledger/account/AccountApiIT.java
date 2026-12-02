package com.guardianservices.payments.ledger.account;

import static com.guardianservices.payments.ledger.support.Auth.as;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.guardianservices.payments.ledger.support.LedgerIntegrationTest;
import java.time.LocalDate;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

class AccountApiIT extends LedgerIntegrationTest {

    @Autowired MockMvc mvc;

    private static String body(String id, String owner, String ccy, String type) {
        return "{\"accountId\":\"%s\",\"ownerRef\":\"%s\",\"currency\":\"%s\",\"type\":\"%s\"}"
                .formatted(id, owner, ccy, type);
    }

    // ---- create (OPS)

    @Test
    void opsCreatesAnAccountOnceAndDuplicatesConflict() throws Exception {
        String id = newAccountId();
        mvc.perform(post("/api/v1/accounts").with(as("ops1", "OPS")).contentType(MediaType.APPLICATION_JSON)
                        .content(body(id, "maker1", "INR", "CUSTOMER")))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.accountId").value(id))
                .andExpect(jsonPath("$.status").value("ACTIVE"));
        mvc.perform(post("/api/v1/accounts").with(as("ops1", "OPS")).contentType(MediaType.APPLICATION_JSON)
                        .content(body(id, "maker1", "INR", "CUSTOMER")))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CONFLICT"));
    }

    @Test
    void onlyOpsMayCreateAccounts() throws Exception {
        for (String role : new String[] {"MAKER", "CHECKER", "ADMIN"}) {
            mvc.perform(post("/api/v1/accounts").with(as("u1", role)).contentType(MediaType.APPLICATION_JSON)
                            .content(body(newAccountId(), "x", "INR", "CUSTOMER")))
                    .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));
        }
    }

    @Test
    void createValidatesInput() throws Exception {
        String[] bad = {
                body("ACC-12", "x", "INR", "CUSTOMER"),               // id too short
                body("acc-12345", "x", "INR", "CUSTOMER"),            // wrong case
                body(newAccountId(), "x", "inr", "CUSTOMER"),         // currency not upper-case
                body(newAccountId(), "x", "INR", "WALLET"),           // unknown type
                body(newAccountId(), "", "INR", "CUSTOMER"),          // blank owner
                "{\"accountId\":\"ACC-12345678\",\"ownerRef\":\"x\",\"currency\":\"INR\",\"type\":\"CUSTOMER\","
                        + "\"admin\":true}"};                         // unknown property
        for (String json : bad) {
            mvc.perform(post("/api/v1/accounts").with(as("ops1", "OPS")).contentType(MediaType.APPLICATION_JSON)
                    .content(json)).andExpect(status().isBadRequest());
        }
        mvc.perform(post("/api/v1/accounts").with(as("ops1", "OPS")).contentType(MediaType.APPLICATION_JSON)
                        .content(body(newAccountId(), "x", "ZZZ", "CUSTOMER")))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    // ---- balance + object-level authorization (IDOR)

    @Test
    void ownerSeesTheirBalanceInMinorUnits() throws Exception {
        String acc = customer("maker1", 1_000);
        send("HoldFunds", transferId(), accountAmount(acc, 300));
        mvc.perform(get("/api/v1/accounts/{id}/balance", acc).with(as("maker1", "MAKER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.postedMinor").value(1_000)).andExpect(jsonPath("$.heldMinor").value(300))
                .andExpect(jsonPath("$.availableMinor").value(700)).andExpect(jsonPath("$.currency").value("INR"));
    }

    @Test
    void aMakerCannotReadSomeoneElsesBalanceOrStatementAndLearnsNothingAboutExistence() throws Exception {
        String acc = customer("maker1", 1_000);
        String today = LocalDate.now(ZoneOffset.UTC).toString();

        mvc.perform(get("/api/v1/accounts/{id}/balance", acc).with(as("maker2", "MAKER")))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOT_FOUND"));
        mvc.perform(get("/api/v1/accounts/{id}/statement", acc).param("from", today).with(as("maker2", "MAKER")))
                .andExpect(status().isNotFound());
        // identical answer for an account that does not exist
        mvc.perform(get("/api/v1/accounts/{id}/balance", "ACC-70000009").with(as("maker2", "MAKER")))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.detail").value("Account not found"));
    }

    @Test
    void checkersAndOpsMayReadAnyAccountOtherRolesMayNot() throws Exception {
        String acc = customer("maker1", 10);
        mvc.perform(get("/api/v1/accounts/{id}/balance", acc).with(as("checker1", "CHECKER"))).andExpect(status().isOk());
        mvc.perform(get("/api/v1/accounts/{id}/balance", acc).with(as("ops1", "OPS"))).andExpect(status().isOk());
        mvc.perform(get("/api/v1/accounts/{id}/balance", acc).with(as("admin1", "ADMIN")))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/accounts/{id}/balance", acc).with(as("nobody"))).andExpect(status().isForbidden());
    }

    @Test
    void pathIdsThatAreNotAccountIdsAreRejected() throws Exception {
        mvc.perform(get("/api/v1/accounts/{id}/balance", "ACC-1' OR '1'='1").with(as("ops1", "OPS")))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/accounts/{id}/balance", "..%2f..%2fetc").with(as("ops1", "OPS")))
                .andExpect(status().is4xxClientError());
    }

    @Test
    void everythingRequiresAToken() throws Exception {
        mvc.perform(get("/api/v1/accounts/ACC-12345678/balance")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/accounts/ACC-12345678/statement").param("from", "2026-01-01"))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v1/accounts").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v1/adjustments").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/accounts/ACC-12345678/balance").param("access_token", "x"))
                .andExpect(status().isUnauthorized());
    }

    // ---- statement

    @Test
    void statementListsPostingsWithinTheDateWindowAndHonoursTheLimit() throws Exception {
        String debtor = customer("maker1", 5_000);
        String creditor = customer("maker2", 0);
        String t = transferId();
        send("HoldFunds", t, accountAmount(debtor, 1_200));
        send("CaptureHold", t, java.util.Map.of());
        send("CreditAccount", t, accountAmount(creditor, 1_200));
        String today = LocalDate.now(ZoneOffset.UTC).toString();

        mvc.perform(get("/api/v1/accounts/{id}/statement", debtor).param("from", today).with(as("maker1", "MAKER")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.lines", hasSize(2)))
                .andExpect(jsonPath("$.lines[0].direction").value("CR"))   // funding
                .andExpect(jsonPath("$.lines[1].direction").value("DR"))   // capture
                .andExpect(jsonPath("$.lines[1].amountMinor").value(1_200))
                .andExpect(jsonPath("$.lines[1].transferId").value(t))
                .andExpect(jsonPath("$.lines[1].description").value("CAPTURE"));
        mvc.perform(get("/api/v1/accounts/{id}/statement", debtor).param("from", today).param("limit", "1")
                        .with(as("maker1", "MAKER"))).andExpect(jsonPath("$.lines", hasSize(1)));
        mvc.perform(get("/api/v1/accounts/{id}/statement", debtor).param("from", "2020-01-01").param("to", "2020-01-31")
                        .with(as("maker1", "MAKER"))).andExpect(jsonPath("$.lines", hasSize(0)));
        mvc.perform(get("/api/v1/accounts/{id}/statement", debtor).param("from", today).param("to", "2020-01-01")
                        .with(as("maker1", "MAKER"))).andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/accounts/{id}/statement", debtor).with(as("maker1", "MAKER")))
                .andExpect(status().isBadRequest());     // from is required
    }
}
