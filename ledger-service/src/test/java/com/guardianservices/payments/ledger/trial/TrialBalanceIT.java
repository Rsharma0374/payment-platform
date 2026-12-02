package com.guardianservices.payments.ledger.trial;

import static com.guardianservices.payments.ledger.support.Auth.as;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.guardianservices.payments.ledger.support.LedgerIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;

class TrialBalanceIT extends LedgerIntegrationTest {

    @Autowired MockMvc mvc;

    private JsonNode inr() throws Exception {
        String body = mvc.perform(get("/api/v1/ledger/trial-balance").with(as("ops1", "OPS")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        for (JsonNode c : mapper.readTree(body).get("currencies")) {
            if ("INR".equals(c.get("currency").asText())) {
                return c;
            }
        }
        throw new AssertionError("no INR totals in " + body);
    }

    @Test
    void opsSeesBalancedBooksWithHeldFundsMatchingActiveHolds() throws Exception {
        String acc = customer(10_000);
        send("HoldFunds", transferId(), accountAmount(acc, 2_500));

        mvc.perform(get("/api/v1/ledger/trial-balance").with(as("ops1", "OPS"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.balanced").value(true)).andExpect(jsonPath("$.driftAccounts").isEmpty());
        JsonNode inr = inr();
        assertThat(inr.get("balanced").asBoolean()).isTrue();
        assertThat(inr.get("postedTotal").asLong()).isZero();                    // CR total == DR total
        assertThat(inr.get("debitTotal").asLong()).isEqualTo(inr.get("creditTotal").asLong());
        assertThat(inr.get("customerTotal").asLong()).isPositive();               // money sits on customer accounts
        assertThat(inr.get("heldTotal").asLong()).isEqualTo(inr.get("activeHoldsTotal").asLong()).isPositive();
    }

    @Test
    void aTamperedCachedBalanceShowsUpAsDriftAndUnbalancedBooks() throws Exception {
        String acc = customer(1_000);
        jdbc.update("UPDATE accounts SET posted_balance = posted_balance + 7 WHERE account_id = ?", acc);
        try {
            mvc.perform(get("/api/v1/ledger/trial-balance").with(as("ops1", "OPS"))).andExpect(status().isOk())
                    .andExpect(jsonPath("$.balanced").value(false))
                    .andExpect(jsonPath("$.driftAccounts[0]").value(acc));
            assertThat(inr().get("postedTotal").asLong()).isEqualTo(7);
        } finally {
            jdbc.update("UPDATE accounts SET posted_balance = posted_balance - 7 WHERE account_id = ?", acc);
        }
    }

    @Test
    void onlyOpsMayRead() throws Exception {
        for (String role : new String[] {"MAKER", "CHECKER", "ADMIN"}) {
            mvc.perform(get("/api/v1/ledger/trial-balance").with(as("u1", role))).andExpect(status().isForbidden());
        }
        mvc.perform(get("/api/v1/ledger/trial-balance")).andExpect(status().isUnauthorized());
    }
}
