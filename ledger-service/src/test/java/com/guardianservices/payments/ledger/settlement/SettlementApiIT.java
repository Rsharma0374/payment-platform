package com.guardianservices.payments.ledger.settlement;

import static com.guardianservices.payments.ledger.support.Auth.as;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.guardianservices.payments.ledger.support.LedgerIntegrationTest;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;

/** The ledger read API that reconciliation uses (ARCHITECTURE section 11). */
class SettlementApiIT extends LedgerIntegrationTest {

    @Autowired MockMvc mvc;

    private static String today() {
        return LocalDate.now(ZoneOffset.UTC).toString();
    }

    /** A completed transfer carrying the given endToEndId. */
    private void settle(String e2e, long amount) {
        String debtor = customer(amount * 2);
        String creditor = customer(0);
        String t = transferId();
        send("HoldFunds", t, accountAmount(debtor, amount));
        send("CaptureHold", t, Map.of("endToEndId", e2e));
        send("CreditAccount", t, Map.of("accountId", creditor, "amountMinor", amount, "currency", CCY,
                "endToEndId", e2e));
    }

    private JsonNode page(String params) throws Exception {
        String body = mvc.perform(get("/api/v1/ledger/settlement-postings?" + params).with(as("recon-svc", "OPS")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return mapper.readTree(body);
    }

    private List<JsonNode> forE2e(JsonNode page, String e2e) {
        List<JsonNode> out = new ArrayList<>();
        page.get("postings").forEach(p -> {
            if (e2e.equals(p.path("endToEndId").asText(null))) {
                out.add(p);
            }
        });
        return out;
    }

    @Test
    void returnsTheSettlementAccountPostingsOfADayWithTheirEndToEndId() throws Exception {
        String e2e = "E2E-API-" + UUID.randomUUID().toString().substring(0, 8);
        settle(e2e, 4_200);

        List<JsonNode> mine = forE2e(page("date=" + today() + "&limit=1000"), e2e);

        assertThat(mine).hasSize(2);                                      // capture into in-flight, credit out of it
        JsonNode capture = mine.stream().filter(p -> p.get("description").asText().equals("CAPTURE")).findFirst().get();
        JsonNode credit = mine.stream().filter(p -> p.get("description").asText().equals("CREDIT")).findFirst().get();
        assertThat(capture.get("direction").asText()).isEqualTo("CR");
        assertThat(credit.get("direction").asText()).isEqualTo("DR");
        for (JsonNode p : mine) {
            assertThat(p.get("accountId").asText()).isEqualTo("ACC-900001");     // only SETTLEMENT-type accounts
            assertThat(p.get("amountMinor").asLong()).isEqualTo(4_200);
            assertThat(p.get("currency").asText()).isEqualTo("INR");
            assertThat(p.get("kind").asText()).isEqualTo("TRANSFER");
            assertThat(p.get("transferId").asText()).isNotBlank();
            assertThat(p.get("entryId").asText()).isNotBlank();
            assertThat(p.get("postedAt").asText()).isNotBlank();
        }
    }

    @Test
    void customerAccountPostingsAreNeverExposed() throws Exception {
        String e2e = "E2E-API-" + UUID.randomUUID().toString().substring(0, 8);
        settle(e2e, 1_000);
        JsonNode all = page("date=" + today() + "&limit=1000");
        all.get("postings").forEach(p -> assertThat(p.get("accountId").asText()).startsWith("ACC-9"));
    }

    @Test
    void aReversedTransferShowsBothLegsSoReconciliationCanIgnoreIt() throws Exception {
        String e2e = "E2E-REV-" + UUID.randomUUID().toString().substring(0, 8);
        String debtor = customer(5_000);
        String t = transferId();
        send("HoldFunds", t, accountAmount(debtor, 700));
        send("CaptureHold", t, Map.of("endToEndId", e2e));
        send("ReverseCapture", t, Map.of("endToEndId", e2e));

        List<JsonNode> mine = forE2e(page("date=" + today() + "&limit=1000"), e2e);

        assertThat(mine).extracting(p -> p.get("description").asText()).containsExactlyInAnyOrder("CAPTURE",
                "REVERSE_CAPTURE");
        assertThat(mine).extracting(p -> p.get("kind").asText()).contains("REVERSAL");
    }

    @Test
    void pagesAreWalkedWithTheCursorWithoutGapsOrRepeats() throws Exception {
        for (int i = 0; i < 3; i++) {
            settle("E2E-PAGE-" + i + "-" + UUID.randomUUID().toString().substring(0, 6), 100 + i);
        }
        List<Long> ids = new ArrayList<>();
        long after = 0;
        int pages = 0;
        while (true) {
            JsonNode p = page("date=" + today() + "&limit=2&afterId=" + after);
            assertThat(p.get("postings").size()).isLessThanOrEqualTo(2);
            p.get("postings").forEach(x -> ids.add(x.get("postingId").asLong()));
            pages++;
            if (!p.hasNonNull("nextAfterId")) {          // null cursor is omitted (non_null JSON): last page
                break;
            }
            after = p.get("nextAfterId").asLong();
            assertThat(pages).isLessThan(10_000);
        }
        assertThat(pages).isGreaterThan(1);
        assertThat(ids).isSorted().doesNotHaveDuplicates();
        assertThat(ids).hasSameSizeAs(forAllIds());
    }

    private List<Long> forAllIds() throws Exception {
        return java.util.stream.StreamSupport.stream(page("date=" + today() + "&limit=1000").get("postings")
                .spliterator(), false).map(p -> p.get("postingId").asLong()).toList();
    }

    @Test
    void otherDatesAreEmptyAndInputIsValidated() throws Exception {
        mvc.perform(get("/api/v1/ledger/settlement-postings?date=" + LocalDate.now(ZoneOffset.UTC).plusDays(1))
                        .with(as("recon-svc", "OPS"))).andExpect(status().isOk()).andExpect(jsonPath("$.postings", hasSize(0)))
                .andExpect(jsonPath("$.nextAfterId").doesNotExist());
        for (String bad : new String[] {"", "date=nope", "date=2026-13-45", "date=" + today() + "&afterId=-1",
                "date=" + today() + "&limit=abc"}) {
            mvc.perform(get("/api/v1/ledger/settlement-postings?" + bad).with(as("recon-svc", "OPS")))
                    .andExpect(status().isBadRequest());
        }
        // an oversized limit is capped, not an error
        assertThat(page("date=" + today() + "&limit=100000").get("postings").size()).isLessThanOrEqualTo(1000);
    }

    @Test
    void onlyOpsMayReadItAndTokensAreRequired() throws Exception {
        for (String role : new String[] {"MAKER", "CHECKER", "ADMIN"}) {
            mvc.perform(get("/api/v1/ledger/settlement-postings?date=" + today()).with(as("u1", role)))
                    .andExpect(status().isForbidden());
        }
        mvc.perform(get("/api/v1/ledger/settlement-postings?date=" + today())).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/ledger/settlement-postings?date=" + today()).param("access_token", "x"))
                .andExpect(status().isUnauthorized());
    }
}
