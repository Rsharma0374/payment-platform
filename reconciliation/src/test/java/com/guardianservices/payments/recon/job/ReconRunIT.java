package com.guardianservices.payments.recon.job;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.guardianservices.payments.common.errors.ErrorCode;
import com.guardianservices.payments.common.errors.PaymentsException;
import com.guardianservices.payments.recon.report.BreakRow;
import com.guardianservices.payments.recon.report.RunRow;
import com.guardianservices.payments.recon.support.ReconIntegrationTest;
import com.guardianservices.payments.recon.support.TestEnv;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** Fixture files that produce each break type, idempotent re-runs, and every way a run can fail. */
class ReconRunIT extends ReconIntegrationTest {

    @Autowired ReconScheduler scheduler;
    @Autowired com.guardianservices.payments.recon.ledger.ServiceTokenProvider tokens;

    private PaymentsException failure(LocalDate date, boolean accept) {
        try {
            runService.run(date, "ops1", accept);
        } catch (PaymentsException e) {
            return e;
        }
        throw new AssertionError("Expected the run to fail");
    }

    // ---------------------------------------------------------------- each break type, from fixture files

    @Test
    void aDayWithEveryKindOfBreakIsReconciledAndRecorded() {
        LocalDate date = newDate();
        aDayWithEveryKindOfBreak(date);
        double missingInSettlement = counter("recon.breaks", "type", "MISSING_IN_SETTLEMENT");
        double missingInLedger = counter("recon.breaks", "type", "MISSING_IN_LEDGER");
        double mismatch = counter("recon.breaks", "type", "AMOUNT_MISMATCH");
        double duplicate = counter("recon.breaks", "type", "DUPLICATE_IN_SETTLEMENT");
        double completed = counter("recon.runs", "status", "COMPLETED");

        RunRow run = runService.run(date, "ops1", false);

        assertThat(run.status()).isEqualTo("COMPLETED");
        assertThat(run.businessDate()).isEqualTo(date);
        assertThat(run.triggeredBy()).isEqualTo("ops1");
        assertThat(run.ledgerCount()).isEqualTo(4);
        assertThat(run.settlementCount()).isEqualTo(4);                           // A, C, D, E
        assertThat(run.matchedCount()).isEqualTo(2);                              // A, and E's single payment
        assertThat(run.breakCount()).isEqualTo(4);
        assertThat(run.ignoredCount()).isEqualTo(1);                              // the REJECTED row
        assertThat(run.ledgerTotalMinor()).isEqualTo(1_200);
        assertThat(run.settlementTotalMinor()).isEqualTo(100 + 300 + 399 + 1_000);
        assertThat(run.runCount()).isEqualTo(1);
        assertThat(run.failureReason()).isNull();
        assertThat(run.finishedAt()).isNotNull();
        assertThat(run.settlementChecksum()).hasSize(64);

        BreakRow b = breakOf(run, "B-ONLY-LEDGER", "MISSING_IN_SETTLEMENT");
        assertThat(b.ledgerAmountMinor()).isEqualTo(200);
        assertThat(b.settlementAmountMinor()).isNull();
        assertThat(b.status()).isEqualTo("OPEN");
        BreakRow c = breakOf(run, "C-ONLY-FILE", "MISSING_IN_LEDGER");
        assertThat(c.ledgerAmountMinor()).isNull();
        assertThat(c.settlementAmountMinor()).isEqualTo(300);
        BreakRow d = breakOf(run, "D-DIFF", "AMOUNT_MISMATCH");
        assertThat(d.ledgerAmountMinor()).isEqualTo(400);
        assertThat(d.settlementAmountMinor()).isEqualTo(399);
        BreakRow e = breakOf(run, "E-DUP", "DUPLICATE_IN_SETTLEMENT");
        assertThat(e.settlementAmountMinor()).isEqualTo(1_000);

        // each detected break starts its history, and bumps recon_breaks_total{type}
        assertThat(breaks.events(b.breakId())).singleElement().satisfies(ev -> {
            assertThat(ev.toStatus()).isEqualTo("OPEN");
            assertThat(ev.actor()).isEqualTo("system:recon");
        });
        assertThat(counter("recon.breaks", "type", "MISSING_IN_SETTLEMENT")).isEqualTo(missingInSettlement + 1);
        assertThat(counter("recon.breaks", "type", "MISSING_IN_LEDGER")).isEqualTo(missingInLedger + 1);
        assertThat(counter("recon.breaks", "type", "AMOUNT_MISMATCH")).isEqualTo(mismatch + 1);
        assertThat(counter("recon.breaks", "type", "DUPLICATE_IN_SETTLEMENT")).isEqualTo(duplicate + 1);
        assertThat(counter("recon.runs", "status", "COMPLETED")).isEqualTo(completed + 1);
        assertThat(meters.get("recon.open.breaks").tag("type", "AMOUNT_MISMATCH").gauge().value()).isGreaterThanOrEqualTo(1);
    }

    @Test
    void aPerfectDayHasNoBreaks() {
        LocalDate date = newDate();
        ledger(date, paid("P-1", 10), paid("P-2", 20));
        settlementFile(date, "P-1,10,INR,SETTLED", "P-2,20,INR,SETTLED");
        RunRow run = runService.run(date, "ops1", false);
        assertThat(run.status()).isEqualTo("COMPLETED");
        assertThat(run.matchedCount()).isEqualTo(2);
        assertThat(run.breakCount()).isZero();
        assertThat(breaksOf(run)).isEmpty();
    }

    @Test
    void aQuietDayWithAnEmptyFileAndNoPostingsCompletes() {
        LocalDate date = newDate();
        ledger(date);
        settlementFile(date);
        RunRow run = runService.run(date, "ops1", false);
        assertThat(run.status()).isEqualTo("COMPLETED");
        assertThat(run.ledgerCount()).isZero();
        assertThat(run.breakCount()).isZero();
    }

    @Test
    void thePagesOfALargeLedgerDayAreAllRead() {
        LocalDate date = newDate();
        TestEnv.LEDGER.stubFor(get(urlPathEqualTo("/api/v1/ledger/settlement-postings"))
                .withQueryParam("date", equalTo(date.toString())).withQueryParam("afterId", equalTo("0"))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json").withBody(
                        "{\"date\":\"" + date + "\",\"postings\":[" + paid("PG-1", 11) + "," + paid("PG-2", 22)
                                + "],\"nextAfterId\":5000}")));
        TestEnv.LEDGER.stubFor(get(urlPathEqualTo("/api/v1/ledger/settlement-postings"))
                .withQueryParam("date", equalTo(date.toString())).withQueryParam("afterId", equalTo("5000"))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json").withBody(
                        "{\"date\":\"" + date + "\",\"postings\":[" + paid("PG-3", 33) + "]}")));
        settlementFile(date, "PG-1,11,INR,SETTLED", "PG-2,22,INR,SETTLED", "PG-3,33,INR,SETTLED");

        RunRow run = runService.run(date, "ops1", false);

        assertThat(run.matchedCount()).isEqualTo(3);
        assertThat(run.breakCount()).isZero();
        TestEnv.LEDGER.verify(2, getRequestedFor(urlPathEqualTo("/api/v1/ledger/settlement-postings")));
    }

    // ---------------------------------------------------------------- idempotent re-run of the same date

    @Test
    void reRunningTheSameDateChangesNothing() {
        LocalDate date = newDate();
        aDayWithEveryKindOfBreak(date);
        RunRow first = runService.run(date, "ops1", false);
        List<String> ids = breaksOf(first).stream().map(b -> b.breakId().toString()).sorted().toList();
        double detected = counter("recon.breaks", "type", "AMOUNT_MISMATCH");

        RunRow again = runService.run(date, "ops2", false);

        assertThat(again.runId()).isEqualTo(first.runId());                       // the same run, reused
        assertThat(again.runCount()).isEqualTo(2);
        assertThat(again.triggeredBy()).isEqualTo("ops2");
        assertThat(again.status()).isEqualTo("COMPLETED");
        assertThat(again.breakCount()).isEqualTo(first.breakCount());
        assertThat(again.matchedCount()).isEqualTo(first.matchedCount());
        assertThat(again.settlementChecksum()).isEqualTo(first.settlementChecksum());
        assertThat(count("SELECT count(*) FROM runs WHERE business_date = ?", date)).isEqualTo(1);
        assertThat(breaksOf(again).stream().map(b -> b.breakId().toString()).sorted().toList()).isEqualTo(ids);
        assertThat(counter("recon.breaks", "type", "AMOUNT_MISMATCH")).isEqualTo(detected);      // not re-counted
        for (BreakRow b : breaksOf(again)) {
            assertThat(breaks.events(b.breakId())).hasSize(1);                    // no duplicate history either
        }
    }

    @Test
    void whatAPersonDecidedSurvivesAReRun() {
        LocalDate date = newDate();
        aDayWithEveryKindOfBreak(date);
        RunRow run = runService.run(date, "ops1", false);
        BreakRow b = breakOf(run, "B-ONLY-LEDGER", "MISSING_IN_SETTLEMENT");
        BreakRow d = breakOf(run, "D-DIFF", "AMOUNT_MISMATCH");
        reports.investigate(d.breakId(), "ops1");
        reports.resolve(b.breakId(), "Scheme confirmed it settles tomorrow", "ops1");

        RunRow again = runService.run(date, "ops2", false);

        BreakRow resolved = breakOf(again, "B-ONLY-LEDGER", "MISSING_IN_SETTLEMENT");
        assertThat(resolved.status()).isEqualTo("RESOLVED");
        assertThat(resolved.resolution()).isEqualTo("Scheme confirmed it settles tomorrow");
        assertThat(resolved.resolvedBy()).isEqualTo("ops1");
        assertThat(breakOf(again, "D-DIFF", "AMOUNT_MISMATCH").status()).isEqualTo("INVESTIGATING");
        assertThat(again.breakCount()).isEqualTo(4);                              // still a break in the data
    }

    @Test
    void aBreakThatNoLongerAppliesIsAutoResolvedAndReopensIfItComesBack() {
        LocalDate date = newDate();
        ledger(date, paid("A-OK", 100));
        settlementFile(date, "A-OK,100,INR,SETTLED", "LATE-1,300,INR,SETTLED");
        RunRow run = runService.run(date, "ops1", false);
        BreakRow late = breakOf(run, "LATE-1", "MISSING_IN_LEDGER");
        assertThat(late.status()).isEqualTo("OPEN");

        // the ledger catches up (e.g. a late credit): the break disappears
        ledger(date, paid("A-OK", 100), paid("LATE-1", 300));
        RunRow healed = runService.run(date, "ops1", false);
        BreakRow gone = breakOf(healed, "LATE-1", "MISSING_IN_LEDGER");
        assertThat(gone.status()).isEqualTo("RESOLVED");
        assertThat(gone.resolvedBy()).isEqualTo("system:recon");
        assertThat(gone.resolution()).contains("Auto-resolved");
        assertThat(healed.breakCount()).isZero();
        assertThat(healed.matchedCount()).isEqualTo(2);

        // the data reverts: an auto-resolved break comes back
        ledger(date, paid("A-OK", 100));
        RunRow back = runService.run(date, "ops1", false);
        assertThat(breakOf(back, "LATE-1", "MISSING_IN_LEDGER").status()).isEqualTo("OPEN");
        assertThat(back.breakCount()).isEqualTo(1);
        assertThat(breaks.events(late.breakId())).extracting(e -> e.toStatus() + "/" + e.actor())
                .containsExactly("OPEN/system:recon", "RESOLVED/system:recon", "OPEN/system:recon");
    }

    // ---------------------------------------------------------------- a replaced settlement file (SECURITY A1)

    @Test
    void aSettlementFileThatChangedSinceItWasReconciledIsNotAcceptedSilently() {
        LocalDate date = newDate();
        aDayWithEveryKindOfBreak(date);
        RunRow first = runService.run(date, "ops1", false);
        double failed = counter("recon.runs", "status", "FAILED");

        // someone swaps in a file that "fixes" the mismatch (a valid manifest goes with it)
        settlementFile(date, "A-OK,100,INR,SETTLED", "D-DIFF,400,INR,SETTLED", "E-DUP,500,INR,SETTLED",
                "B-ONLY-LEDGER,200,INR,SETTLED");
        PaymentsException e = failure(date, false);

        assertThat(e.code()).isEqualTo(ErrorCode.RECON_FAILED);
        assertThat(e.getMessage()).contains("changed since it was reconciled");
        RunRow kept = runs.findByDate(date).orElseThrow();
        assertThat(kept.status()).isEqualTo("COMPLETED");                          // the earlier result still stands
        assertThat(kept.settlementChecksum()).isEqualTo(first.settlementChecksum());
        assertThat(kept.breakCount()).isEqualTo(4);
        assertThat(kept.failureReason()).startsWith("Last re-run failed:");
        assertThat(breaksOf(kept)).hasSize(4);
        assertThat(counter("recon.runs", "status", "FAILED")).isEqualTo(failed + 1);

        // an OPS user who knows the correction is genuine may accept it, and it is recorded
        RunRow accepted = runService.run(date, "ops1", true);
        assertThat(accepted.status()).isEqualTo("COMPLETED");
        assertThat(accepted.acceptedChangedFile()).isTrue();
        assertThat(accepted.settlementChecksum()).isNotEqualTo(first.settlementChecksum());
        assertThat(accepted.failureReason()).isNull();
        assertThat(accepted.breakCount()).isZero();                                // the new file reconciles cleanly
    }

    @Test
    void acceptingAChangedFileIsNotRecordedWhenTheFileDidNotChange() {
        LocalDate date = newDate();
        aDayWithEveryKindOfBreak(date);
        runService.run(date, "ops1", false);
        assertThat(runService.run(date, "ops1", true).acceptedChangedFile()).isFalse();
    }

    // ---------------------------------------------------------------- every way a run can fail

    @Test
    void noSettlementFileFailsTheRunAndLeavesNoBreaks() {
        LocalDate date = newDate();
        ledger(date, paid("A", 1));
        PaymentsException e = failure(date, false);
        assertThat(e.code()).isEqualTo(ErrorCode.RECON_FAILED);
        assertThat(e.getMessage()).contains("no settlement file").contains(date.toString());
        RunRow run = runs.findByDate(date).orElseThrow();
        assertThat(run.status()).isEqualTo("FAILED");
        assertThat(run.failureReason()).contains("no settlement file");
        assertThat(breaksOf(run)).isEmpty();
    }

    @Test
    void aTamperedFileOrMissingManifestFailsTheRun() {
        LocalDate date = newDate();
        ledger(date, paid("A", 1));
        byte[] content = (HEADER + "\nA,1,INR,SETTLED\n").getBytes(StandardCharsets.UTF_8);
        writeFile(date, content, true);
        byte[] tampered = (HEADER + "\nA,9,INR,SETTLED\n").getBytes(StandardCharsets.UTF_8);
        writeFile(date, tampered, false);                                          // new content, old manifest kept
        try {
            java.nio.file.Files.writeString(TestEnv.SETTLEMENT_DIR.resolve("settlement-" + date + ".csv.sha256"),
                    sha256(content));
        } catch (java.io.IOException io) {
            throw new IllegalStateException(io);
        }
        assertThat(failure(date, false).getMessage()).contains("Checksum mismatch");

        LocalDate other = newDate();
        ledger(other, paid("A", 1));
        writeFile(other, content, false);                                          // no manifest at all
        assertThat(failure(other, false).getMessage()).contains("No checksum manifest");
    }

    @Test
    void anInvalidCsvFailsTheWholeRunAndNamesTheLine() {
        LocalDate date = newDate();
        ledger(date, paid("A", 1));
        settlementFile(date, "A,1,INR,SETTLED", "B,not-a-number,INR,SETTLED");
        assertThat(failure(date, false).getMessage()).contains("Line 3");
        assertThat(breaksOf(runs.findByDate(date).orElseThrow())).isEmpty();      // never reconcile half a file
    }

    @Test
    void aLedgerThatIsDownOrRefusesTheTokenFailsTheRun() {
        LocalDate date = newDate();
        settlementFile(date, "A,1,INR,SETTLED");
        TestEnv.LEDGER.stubFor(get(urlPathEqualTo("/api/v1/ledger/settlement-postings"))
                .willReturn(aResponse().withStatus(503)));
        assertThat(failure(date, false).getMessage()).contains("ledger answered 503");
        assertThat(runs.findByDate(date).orElseThrow().status()).isEqualTo("FAILED");

        TestEnv.LEDGER.stubFor(get(urlPathEqualTo("/api/v1/ledger/settlement-postings"))
                .willReturn(aResponse().withStatus(403)));
        assertThat(failure(date, false).getMessage()).contains("403");

        TestEnv.LEDGER.stubFor(post(urlPathEqualTo("/auth-service/v1/auth/service-token"))
                .willReturn(aResponse().withStatus(401)));
        assertThat(failure(date, false).getMessage()).containsAnyOf("UAM login failed", "403");
    }

    @Test
    void aFailedRunRecoversOnTheNextAttemptOnTheSameRow() {
        LocalDate date = newDate();
        ledger(date, paid("A", 1));
        assertThat(failure(date, false).code()).isEqualTo(ErrorCode.RECON_FAILED);          // no file yet
        settlementFile(date, "A,1,INR,SETTLED");                                           // it arrives

        RunRow run = runService.run(date, "ops1", false);

        assertThat(run.status()).isEqualTo("COMPLETED");
        assertThat(run.failureReason()).isNull();
        assertThat(run.runCount()).isEqualTo(2);
        assertThat(count("SELECT count(*) FROM runs WHERE business_date = ?", date)).isEqualTo(1);
    }

    // ---------------------------------------------------------------- concurrency

    @Test
    void aSecondRunWhileOneIsInProgressIsRefused() throws Exception {
        LocalDate date = newDate();
        settlementFile(date, "A,1,INR,SETTLED");
        TestEnv.LEDGER.stubFor(get(urlPathEqualTo("/api/v1/ledger/settlement-postings"))
                .withQueryParam("date", equalTo(date.toString()))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json")
                        .withFixedDelay(1500).withBody("{\"date\":\"" + date + "\",\"postings\":[" + paid("A", 1) + "]}")));

        CompletableFuture<RunRow> slow = CompletableFuture.supplyAsync(() -> runService.run(date, "ops1", false));
        Thread.sleep(500);
        assertThat(count("SELECT count(*) FROM runs WHERE business_date = ? AND status = 'RUNNING'", date)).isEqualTo(1);

        assertThatThrownBy(() -> runService.run(date, "ops2", false)).isInstanceOf(PaymentsException.class)
                .satisfies(e -> assertThat(((PaymentsException) e).code()).isEqualTo(ErrorCode.REQUEST_IN_PROGRESS));

        RunRow done = slow.get();
        assertThat(done.status()).isEqualTo("COMPLETED");
        assertThat(done.runCount()).isEqualTo(1);                                 // the refused attempt left no trace
    }

    @Test
    void aCrashedRunIsTakenOverOnceItIsStale() {
        LocalDate date = newDate();
        ledger(date, paid("A", 1));
        settlementFile(date, "A,1,INR,SETTLED");
        jdbc.update("INSERT INTO runs (run_id, business_date, status, triggered_by, started_at) "
                + "VALUES (gen_random_uuid(), ?, 'RUNNING', 'ops-crashed', now() - interval '20 minutes')", date);

        RunRow run = runService.run(date, "ops1", false);

        assertThat(run.status()).isEqualTo("COMPLETED");
        assertThat(run.triggeredBy()).isEqualTo("ops1");
    }

    // ---------------------------------------------------------------- scheduling and the service account

    @Test
    void theEndOfDaySchedulerReconcilesTodayAndNeverThrows() {
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        jdbc.update("DELETE FROM breaks WHERE run_id IN (SELECT run_id FROM runs WHERE business_date = ?)", today);
        jdbc.update("DELETE FROM runs WHERE business_date = ?", today);
        ledger(today, paid("S-1", 5));
        settlementFile(today, "S-1,5,INR,SETTLED");

        scheduler.endOfDay();

        RunRow run = runs.findByDate(today).orElseThrow();
        assertThat(run.status()).isEqualTo("COMPLETED");
        assertThat(run.triggeredBy()).isEqualTo("system:scheduler");

        // tomorrow's problem cannot break the scheduler: a failure is recorded, not thrown
        jdbc.update("DELETE FROM runs WHERE business_date = ?", today);
        try {
            java.nio.file.Files.deleteIfExists(TestEnv.SETTLEMENT_DIR.resolve("settlement-" + today + ".csv"));
        } catch (java.io.IOException io) {
            throw new IllegalStateException(io);
        }
        scheduler.endOfDay();
        assertThat(runs.findByDate(today).orElseThrow().status()).isEqualTo("FAILED");
    }

    @Test
    void theLedgerIsAskedForTheRightDateAsTheServiceAccount() {
        tokens.invalidate();                                                       // earlier tests cached a token
        LocalDate date = newDate();
        ledger(date);
        settlementFile(date);
        runService.run(date, "ops1", false);
        TestEnv.LEDGER.verify(getRequestedFor(urlPathEqualTo("/api/v1/ledger/settlement-postings"))
                .withQueryParam("date", equalTo(date.toString())));
        TestEnv.LEDGER.verify(com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor(
                urlPathEqualTo("/auth-service/v1/auth/service-token"))
                .withRequestBody(com.github.tomakehurst.wiremock.client.WireMock.matching(".*recon-svc.*")));
    }
}
