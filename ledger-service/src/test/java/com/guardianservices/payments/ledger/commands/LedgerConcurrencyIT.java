package com.guardianservices.payments.ledger.commands;

import static org.assertj.core.api.Assertions.assertThat;

import com.guardianservices.payments.common.events.EventEnvelope;
import com.guardianservices.payments.ledger.drift.BalanceDriftJob;
import com.guardianservices.payments.ledger.support.LedgerIntegrationTest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** 50 parallel debits against one account: no overdraft, no lost update, every loser fails cleanly. */
class LedgerConcurrencyIT extends LedgerIntegrationTest {

    private static final int PARALLEL = 50;
    private static final long HOLD = 100;

    @Autowired BalanceDriftJob driftJob;

    private <T> List<T> runInParallel(List<java.util.concurrent.Callable<T>> tasks) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
        CountDownLatch start = new CountDownLatch(1);
        List<Future<T>> futures = new ArrayList<>();
        for (var task : tasks) {
            futures.add(pool.submit(() -> {
                start.await();
                return task.call();
            }));
        }
        start.countDown();
        List<T> out = new ArrayList<>();
        for (Future<T> f : futures) {
            out.add(f.get());
        }
        pool.shutdown();
        return out;
    }

    @Test
    void fiftyParallelHoldsThenCapturesOnOneAccountKeepEveryInvariant() throws Exception {
        String debtor = customer(2_500);               // room for 25 of the 50 holds
        String inFlight = "ACC-900001";
        long inFlightBefore = account(inFlight).postedBalance();

        List<String> transfers = new ArrayList<>();
        List<java.util.concurrent.Callable<String>> holdTasks = new ArrayList<>();
        for (int i = 0; i < PARALLEL; i++) {
            String t = transferId();
            transfers.add(t);
            holdTasks.add(() -> {
                processor.process(command("HoldFunds", t, accountAmount(debtor, HOLD)));
                return t;
            });
        }
        runInParallel(holdTasks);

        Map<String, EventEnvelope> outcome = transfers.stream().collect(Collectors.toMap(t -> t,
                t -> replies(t).get(0)));
        List<String> held = outcome.entrySet().stream().filter(e -> e.getValue().type().equals("FundsHeld"))
                .map(Map.Entry::getKey).toList();
        // every command got exactly one terminal answer; losers failed for a known, clean reason
        assertThat(outcome).hasSize(PARALLEL);
        outcome.values().stream().filter(r -> r.type().equals("HoldRejected"))
                .forEach(r -> assertThat(reason(r)).isIn("INSUFFICIENT_FUNDS", "CONTENTION"));
        assertThat(held).isNotEmpty().hasSizeLessThanOrEqualTo(25);
        // no lost update, no overdraft
        assertThat(account(debtor).heldBalance()).isEqualTo(HOLD * held.size());
        assertThat(account(debtor).available()).isGreaterThanOrEqualTo(0);
        assertThat(jdbc.queryForObject("SELECT COALESCE(SUM(amount_minor), 0) FROM holds WHERE account_id = ? "
                + "AND status = 'ACTIVE'", Long.class, debtor)).isEqualTo(HOLD * held.size());

        // now capture them all at once: every capture also hits the hot in-flight account
        List<java.util.concurrent.Callable<String>> captureTasks = new ArrayList<>();
        for (String t : held) {
            captureTasks.add(() -> {
                processor.process(command("CaptureHold", t, Map.of()));
                return t;
            });
        }
        runInParallel(captureTasks);
        long captured = held.stream().filter(t -> replies(t).stream().anyMatch(r -> r.type().equals("HoldCaptured")))
                .count();
        assertThat(captured).isEqualTo(held.size());   // pessimistic in-flight lock + versioned debtor row

        assertThat(account(debtor).postedBalance()).isEqualTo(2_500 - HOLD * captured);
        assertThat(account(debtor).heldBalance()).isZero();
        assertThat(account(inFlight).postedBalance()).isEqualTo(inFlightBefore + HOLD * captured);
        assertThat(driftJob.runOnce()).doesNotContain(debtor, inFlight);
    }
}
