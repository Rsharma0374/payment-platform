package com.guardianservices.payments.ledger.security;

import static com.guardianservices.payments.ledger.support.Auth.as;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.guardianservices.payments.ledger.support.LedgerIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;

/** SECURITY A4: the response headers every API answer carries. */
class SecurityHeadersIT extends LedgerIntegrationTest {

    @Autowired MockMvc mvc;

    @Test
    void httpsResponsesCarryHstsAndEveryResponseIsNoStoreAndNoSniff() throws Exception {
        mvc.perform(get("/api/v1/ledger/trial-balance").secure(true).with(as("ops1", "OPS")))
                .andExpect(status().isOk())
                .andExpect(header().string("Strict-Transport-Security", org.hamcrest.Matchers.containsString("max-age=31536000")))
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"));
    }

    @Test
    void errorResponsesAreAlsoNotCacheable() throws Exception {
        mvc.perform(get("/api/v1/ledger/trial-balance"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")));
    }
}
