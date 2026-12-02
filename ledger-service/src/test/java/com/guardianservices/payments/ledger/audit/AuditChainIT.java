package com.guardianservices.payments.ledger.audit;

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

/** SEC-08: the ledger keeps a tamper-evident record of the human actions that change it. */
class AuditChainIT extends LedgerIntegrationTest {

    @Autowired MockMvc mvc;

    @Test
    void accountCreationAndBothAdjustmentApprovalsAreChainedAndTheRuntimeRoleCannotRewriteThem() throws Exception {
        String a = newAccountId();
        String b = newAccountId();
        for (String id : new String[] {a, b}) {
            mvc.perform(post("/api/v1/accounts").with(as("ops1", "OPS")).contentType(MediaType.APPLICATION_JSON)
                    .content("{\"accountId\":\"%s\",\"ownerRef\":\"o\",\"currency\":\"INR\",\"type\":\"CUSTOMER\"}"
                            .formatted(id))).andExpect(status().isCreated());
        }
        assertThat(jdbc.queryForObject("SELECT actor FROM audit_log WHERE resource_id = ? AND action = 'ACCOUNT_CREATED'",
                String.class, a)).isEqualTo("ops1");

        fund(a, 10_000);
        String body = mvc.perform(post("/api/v1/adjustments").with(as("ops1", "OPS")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"debitAccount\":\"%s\",\"creditAccount\":\"%s\",\"amountMinor\":500,\"currency\":\"INR\","
                                .formatted(a, b) + "\"reason\":\"test correction\"}"))
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
        String adjustmentId = mapper.readTree(body).get("adjustmentId").asText();
        mvc.perform(post("/api/v1/adjustments/" + adjustmentId + "/approve").with(as("ops2", "OPS"))).andExpect(status().isOk());

        assertThat(jdbc.queryForList("SELECT action || ':' || actor FROM audit_log WHERE resource_id = ? ORDER BY id",
                String.class, adjustmentId)).containsExactly("ADJUSTMENT_REQUESTED:ops1", "ADJUSTMENT_APPROVED:ops2");
        assertThat(jdbc.queryForObject("SELECT after_state ->> 'status' FROM audit_log WHERE resource_id = ? AND action = 'ADJUSTMENT_APPROVED'",
                String.class, adjustmentId)).isEqualTo("APPLIED");

        mvc.perform(get("/api/v1/audit/verify").with(as("ops1", "OPS"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.valid").value(true));
        mvc.perform(get("/api/v1/audit/verify").with(as("m1", "MAKER"))).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/audit/verify")).andExpect(status().isUnauthorized());

        for (String sql : new String[] {"UPDATE audit_log SET actor = 'mallory'", "DELETE FROM audit_log", "TRUNCATE audit_log"}) {
            assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> jdbc.execute(sql))).as(sql)
                    .hasRootCauseMessage("ERROR: permission denied for table audit_log");
        }
    }
}
