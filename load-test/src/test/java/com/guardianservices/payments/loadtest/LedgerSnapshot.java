package com.guardianservices.payments.loadtest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/** The ledger's own trial balance (GET /api/v1/ledger/trial-balance) for one currency, reduced to what the run compares. */
record LedgerSnapshot(long customerTotal, long postedTotal, long heldTotal, long activeHoldsTotal, long inFlightBalance,
                      long debitTotal, long creditTotal, boolean balanced, List<String> driftAccounts) {

    private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private static final ObjectMapper MAPPER = new ObjectMapper();

    static LedgerSnapshot fetch(String ledgerUrl, String opsToken, String currency) throws Exception {
        HttpResponse<String> response = CLIENT.send(HttpRequest.newBuilder(URI.create(ledgerUrl + "/api/v1/ledger/trial-balance"))
                .header("Authorization", "Bearer " + opsToken).timeout(Duration.ofSeconds(30)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IllegalStateException("trial-balance returned HTTP " + response.statusCode());
        }
        JsonNode root = MAPPER.readTree(response.body());
        for (JsonNode c : root.get("currencies")) {
            if (currency.equals(c.get("currency").asText())) {
                List<String> drift = new ArrayList<>();
                root.get("driftAccounts").forEach(n -> drift.add(n.asText()));
                return new LedgerSnapshot(c.get("customerTotal").asLong(), c.get("postedTotal").asLong(),
                        c.get("heldTotal").asLong(), c.get("activeHoldsTotal").asLong(), c.get("inFlightBalance").asLong(),
                        c.get("debitTotal").asLong(), c.get("creditTotal").asLong(), root.get("balanced").asBoolean(), drift);
            }
        }
        throw new IllegalStateException("no " + currency + " totals in the trial balance");
    }

    /** What must hold once every transfer has settled; an empty list means the money is exactly where it should be. */
    List<String> violationsAfter(LedgerSnapshot before) {
        List<String> v = new ArrayList<>();
        if (customerTotal != before.customerTotal) {
            v.add("customer balances changed: " + before.customerTotal + " -> " + customerTotal + " (money was created or destroyed)");
        }
        if (inFlightBalance != before.inFlightBalance) {
            v.add("in-flight account is not back at " + before.inFlightBalance + ": " + inFlightBalance + " (a transfer is stuck mid-way)");
        }
        if (activeHoldsTotal != before.activeHoldsTotal || heldTotal != before.heldTotal) {
            v.add("held funds differ: holds " + before.activeHoldsTotal + " -> " + activeHoldsTotal + ", held_balance "
                    + before.heldTotal + " -> " + heldTotal);
        }
        if (heldTotal != activeHoldsTotal) {
            v.add("held balances (" + heldTotal + ") do not equal ACTIVE holds (" + activeHoldsTotal + ")");
        }
        if (debitTotal != creditTotal || postedTotal != 0) {
            v.add("books unbalanced: DR " + debitTotal + " CR " + creditTotal + " net posted " + postedTotal);
        }
        if (!driftAccounts.isEmpty()) {
            v.add("balance drift on " + driftAccounts.size() + " account(s): " + driftAccounts);
        }
        if (!balanced) {
            v.add("ledger reports balanced=false");
        }
        return v;
    }
}
