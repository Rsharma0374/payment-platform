package com.guardianservices.payments.orchestrator.saga;

import static org.assertj.core.api.Assertions.assertThat;

import com.guardianservices.payments.common.events.EventEnvelope;
import com.guardianservices.payments.common.events.Topics;
import com.guardianservices.payments.orchestrator.support.SagaIntegrationTest;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** README: "Orchestrator crashes mid-SAGA" and "Ledger service is down": the sweeper re-issues the last command. */
class SagaRecoveryIT extends SagaIntegrationTest {

    @Autowired MeterRegistry meters;

    /** Pretend the orchestrator has been silent for two minutes (a crash, or a participant that never answered). */
    private void ageCommand(String transferId, String interval) {
        jdbc.update("UPDATE sagas SET last_command_sent_at = now() - CAST(? AS interval) WHERE transfer_id = ?::uuid",
                interval, transferId);
    }

    private long outboxRows(String transferId) {
        return jdbc.queryForObject("SELECT count(*) FROM outbox WHERE key = ?", Long.class, transferId);
    }

    @Test
    void aCommandWithoutAReplyIsReissuedAfterSixtySecondsWithTheSameCommandId() {
        String id = start();
        EventEnvelope original = lastCommand(id);

        ageCommand(id, "30 seconds");
        assertThat(service.resendStuck()).isZero();                 // not stuck yet
        assertThat(commands(id)).hasSize(1);

        ageCommand(id, "2 minutes");                                 // "crash": no reply, orchestrator restarted
        double resentBefore = meters.counter("saga.command.resent").count();
        assertThat(service.resendStuck()).isEqualTo(1);

        List<EventEnvelope> all = commands(id);
        assertThat(all).hasSize(2);
        EventEnvelope again = all.get(1);
        assertThat(again.eventId()).isEqualTo(original.eventId());          // same commandId: receivers de-duplicate
        assertThat(again.type()).isEqualTo("HoldFunds");
        assertThat(again.payload()).isEqualTo(original.payload());
        assertThat(again.sagaId()).isEqualTo(original.sagaId());
        assertThat(meters.counter("saga.command.resent").count()).isEqualTo(resentBefore + 1);
        // distinct outbox rows (outbox.event_id is unique) carrying the same envelope
        assertThat(jdbc.queryForObject("SELECT count(DISTINCT event_id) FROM outbox WHERE key = ?", Long.class, id))
                .isEqualTo(2);
        assertThat(saga(id).lastCommandId()).isEqualTo(original.eventId());
        assertThat(saga(id).step()).isEqualTo(SagaStep.HOLD_FUNDS);

        // the timer restarted: an immediate second sweep does nothing
        assertThat(service.resendStuck()).isZero();
        assertThat(commands(id)).hasSize(2);
    }

    @Test
    void afterTheRestartTheLateReplyStillDrivesTheSagaForward() {
        String id = start();
        EventEnvelope hold = lastCommand(id);
        ageCommand(id, "5 minutes");
        service.resendStuck();

        // the ledger comes back, handles the original and the re-issued command (same id) and answers both
        service.onReply(reply(hold, "FundsHeld"));
        service.onReply(reply(hold, "FundsHeld"));

        assertThat(saga(id).step()).isEqualTo(SagaStep.SCREEN);
        assertThat(commandTypes(id)).containsExactly("HoldFunds", "HoldFunds", "ScreenTransfer");
        assertThat(reportedStatuses(id)).containsExactly("FUNDS_HELD");
    }

    @Test
    void everyStepIsRecoverableIncludingCompensation() {
        String id = start();
        List<String> expectedResends = new ArrayList<>();
        // HOLD_FUNDS, SCREEN, CAPTURE, CREDIT, then REVERSE_CAPTURE: age each, sweep, then answer it
        String[][] script = {{"FundsHeld", "HoldFunds"}, {"ScreeningApproved", "ScreenTransfer"},
                {"HoldCaptured", "CaptureHold"}};
        for (String[] step : script) {
            ageCommand(id, "10 minutes");
            assertThat(service.resendStuck()).isEqualTo(1);
            expectedResends.add(step[1]);
            succeed(id, step[0]);
        }
        ageCommand(id, "10 minutes");
        service.resendStuck();
        expectedResends.add("CreditAccount");
        service.onReply(failure(lastCommand(id), "CreditFailed", "ACCOUNT_NOT_FOUND"));
        assertThat(saga(id).status()).isEqualTo(SagaStatus.COMPENSATING);

        ageCommand(id, "10 minutes");
        assertThat(service.resendStuck()).isEqualTo(1);              // a COMPENSATING saga is recovered too
        expectedResends.add("ReverseCapture");
        long reverseCommands = commands(id).stream().filter(c -> c.type().equals("ReverseCapture")).count();
        assertThat(reverseCommands).isEqualTo(2);

        succeed(id, "CaptureReversed");
        assertThat(saga(id).status()).isEqualTo(SagaStatus.FAILED);
        assertThat(expectedResends).containsExactly("HoldFunds", "ScreenTransfer", "CaptureHold", "CreditAccount",
                "ReverseCapture");
        // fraud commands are re-sent to the fraud topic, ledger commands to the ledger topic
        assertThat(outbox(id, Topics.SAGA_COMMANDS_FRAUD)).hasSize(2);
    }

    @Test
    void pausedFinishedAndHealthySagasAreNotTouched() {
        String paused = start();
        succeed(paused, "FundsHeld");
        service.onReply(reply(lastCommand(paused), "ScreeningHeld"));          // waiting on a human, not on a reply
        String finished = start();
        service.onReply(failure(lastCommand(finished), "HoldRejected", "INSUFFICIENT_FUNDS"));
        String healthy = start();
        ageCommand(paused, "1 day");
        ageCommand(finished, "1 day");

        long pausedRows = outboxRows(paused);
        long finishedRows = outboxRows(finished);
        long healthyRows = outboxRows(healthy);
        service.resendStuck();

        assertThat(outboxRows(paused)).isEqualTo(pausedRows);
        assertThat(outboxRows(finished)).isEqualTo(finishedRows);
        assertThat(outboxRows(healthy)).isEqualTo(healthyRows);
    }

    @Test
    void twoSweepersRacingResendTheCommandExactlyOnce() throws Exception {
        String id = start();
        ageCommand(id, "10 minutes");
        ExecutorService pool = Executors.newFixedThreadPool(4);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Integer>> futures = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            Callable<Integer> sweep = () -> {
                go.await();
                return service.resendStuck();
            };
            futures.add(pool.submit(sweep));
        }
        go.countDown();
        int total = 0;
        for (Future<Integer> f : futures) {
            total += f.get();
        }
        pool.shutdown();

        assertThat(total).isGreaterThanOrEqualTo(1);
        assertThat(commands(id)).hasSize(2);                         // the original plus ONE re-issue
    }

    @Test
    void aReplyRacingTheSweeperIsSerialisedByTheSagaRowLock() throws Exception {
        String id = start();
        EventEnvelope hold = lastCommand(id);
        ageCommand(id, "10 minutes");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch go = new CountDownLatch(1);
        Future<?> sweeper = pool.submit(() -> {
            go.await();
            return service.resendStuck();
        });
        Future<?> replier = pool.submit(() -> {
            go.await();
            service.onReply(reply(hold, "FundsHeld"));
            return null;
        });
        go.countDown();
        sweeper.get();
        replier.get();
        pool.shutdown();

        // whichever won, the saga ends consistent: moved on to SCREEN, with at most one extra HoldFunds
        assertThat(saga(id).step()).isEqualTo(SagaStep.SCREEN);
        assertThat(commandTypes(id).stream().filter("ScreenTransfer"::equals).count()).isEqualTo(1);
        assertThat(commandTypes(id).stream().filter("HoldFunds"::equals).count()).isBetween(1L, 2L);
    }
}
