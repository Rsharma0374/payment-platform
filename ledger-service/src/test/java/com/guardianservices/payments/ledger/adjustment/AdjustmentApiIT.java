package com.guardianservices.payments.ledger.adjustment;

import static com.guardianservices.payments.ledger.support.Auth.as;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.guardianservices.payments.ledger.support.LedgerIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

class AdjustmentApiIT extends LedgerIntegrationTest {

    @Autowired MockMvc mvc;

    private String request(String debit, String credit, long amount, String by) throws Exception {
        String json = "{\"debitAccount\":\"%s\",\"creditAccount\":\"%s\",\"amountMinor\":%d,\"currency\":\"INR\","
                + "\"reason\":\"correction\"}";
        String res = mvc.perform(post("/api/v1/adjustments").with(as(by, "OPS")).contentType(MediaType.APPLICATION_JSON)
                        .content(json.formatted(debit, credit, amount)))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.status").value("PENDING"))
                .andReturn().getResponse().getContentAsString();
        return mapper.readTree(res).get("adjustmentId").asText();
    }

    @Test
    void anAdjustmentNeedsTwoDistinctOpsUsersAndPostsOneBalancedEntry() throws Exception {
        String debit = customer(2_000);
        String credit = customer(0);
        String id = request(debit, credit, 750, "ops1");

        // the requester cannot approve their own request
        mvc.perform(post("/api/v1/adjustments/{id}/approve", id).with(as("ops1", "OPS")))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("MAKER_CHECKER_VIOLATION"));
        assertThat(account(credit).postedBalance()).isZero();

        mvc.perform(post("/api/v1/adjustments/{id}/approve", id).with(as("ops2", "OPS")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("APPLIED"))
                .andExpect(jsonPath("$.decidedBy").value("ops2")).andExpect(jsonPath("$.requestedBy").value("ops1"));
        assertThat(account(debit).postedBalance()).isEqualTo(1_250);
        assertThat(account(credit).postedBalance()).isEqualTo(750);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM journal_entries WHERE kind = 'ADJUSTMENT' "
                + "AND command_id = ?::uuid", Integer.class, id)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT created_by FROM journal_entries WHERE command_id = ?::uuid",
                String.class, id)).isEqualTo("ops1+ops2");

        // already decided
        mvc.perform(post("/api/v1/adjustments/{id}/approve", id).with(as("ops3", "OPS")))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("INVALID_STATE"));
        assertThat(account(credit).postedBalance()).isEqualTo(750);
    }

    @Test
    void rejectingNeverPostsAndAlsoNeedsADifferentUser() throws Exception {
        String debit = customer(500);
        String credit = customer(0);
        String id = request(debit, credit, 100, "ops1");

        mvc.perform(post("/api/v1/adjustments/{id}/reject", id).with(as("ops1", "OPS")))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/adjustments/{id}/reject", id).with(as("ops2", "OPS")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("REJECTED"));
        mvc.perform(post("/api/v1/adjustments/{id}/approve", id).with(as("ops3", "OPS")))
                .andExpect(status().isConflict());
        assertThat(account(debit).postedBalance()).isEqualTo(500);
        assertThat(account(credit).postedBalance()).isZero();
    }

    @Test
    void anAdjustmentThatWouldOverdrawACustomerFailsAtApprovalAndStaysPending() throws Exception {
        String debit = customer(100);
        String credit = customer(0);
        String id = request(debit, credit, 1_000, "ops1");

        mvc.perform(post("/api/v1/adjustments/{id}/approve", id).with(as("ops2", "OPS")))
                .andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.code").value("INSUFFICIENT_FUNDS"));
        mvc.perform(get("/api/v1/adjustments/{id}", id).with(as("ops2", "OPS")))
                .andExpect(jsonPath("$.status").value("PENDING"));
        assertThat(account(debit).postedBalance()).isEqualTo(100);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM journal_entries WHERE command_id = ?::uuid",
                Integer.class, id)).isZero();
    }

    @Test
    void onlyOpsMayTouchAdjustmentsAndInputIsValidated() throws Exception {
        String a = customer(10);
        String b = customer(10);
        String json = "{\"debitAccount\":\"%s\",\"creditAccount\":\"%s\",\"amountMinor\":5,\"currency\":\"INR\","
                + "\"reason\":\"x\"}".formatted();
        for (String role : new String[] {"MAKER", "CHECKER", "ADMIN"}) {
            mvc.perform(post("/api/v1/adjustments").with(as("u1", role)).contentType(MediaType.APPLICATION_JSON)
                    .content(json.formatted(a, b))).andExpect(status().isForbidden());
            mvc.perform(post("/api/v1/adjustments/{id}/approve", "018f0000-0000-7000-8000-000000000000")
                    .with(as("u1", role))).andExpect(status().isForbidden());
        }
        String[] bad = {
                json.formatted(a, a),                                  // same account
                json.formatted(a, "ACC-70000003"),                     // unknown account -> 404 handled below
                json.replace("\"amountMinor\":5", "\"amountMinor\":0").formatted(a, b),
                json.replace("\"amountMinor\":5", "\"amountMinor\":-5").formatted(a, b),
                json.replace("\"reason\":\"x\"", "\"reason\":\"\"").formatted(a, b)};
        mvc.perform(post("/api/v1/adjustments").with(as("ops1", "OPS")).contentType(MediaType.APPLICATION_JSON)
                .content(bad[0])).andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/adjustments").with(as("ops1", "OPS")).contentType(MediaType.APPLICATION_JSON)
                .content(bad[1])).andExpect(status().isNotFound());
        for (int i = 2; i < bad.length; i++) {
            mvc.perform(post("/api/v1/adjustments").with(as("ops1", "OPS")).contentType(MediaType.APPLICATION_JSON)
                    .content(bad[i])).andExpect(status().isBadRequest());
        }
        mvc.perform(get("/api/v1/adjustments/{id}", "018f0000-0000-7000-8000-000000000000").with(as("ops1", "OPS")))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/adjustments/{id}/approve", "not-a-uuid").with(as("ops1", "OPS")))
                .andExpect(status().is4xxClientError());
    }
}
