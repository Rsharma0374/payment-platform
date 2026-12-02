# Benchmarks

Measured with `load-test/run.sh` (Gatling `TransferSimulation`, closed model: N concurrent users each looping
*submit transfer -> poll until settled -> confirm COMPLETED*). Every number below was produced on **2026-11-13** on one
laptop, so read them as "what a single developer machine does", not as a capacity statement.

## Environment (be careful quoting these)

* Apple M1, 8 cores, **8 GB RAM**, macOS. Everything ran on that one machine at the same time: five service JVMs
  (`-Xmx384m` each), Postgres, Kafka (single node, no replication), Redis, Prometheus, Grafana, Gatling, IntelliJ IDEA and a
  browser. Docker runs in a VM on the same cores.
* The host was **noisy and swapping** (6 GB swap used, load average between 9 and 80 during the day, caused partly by macOS
  background indexing). An earlier 50-user run in a quieter window completed 684 transfers in 70 s; two later runs at the
  same setting during noise completed 326 and 431. Run-to-run variance on this host is therefore roughly 2x. The table is
  one series, run back to back, not a best-of.
* No OpenTelemetry agent. Dev profile, `payments.outbox.poll-interval=200ms`, default listener concurrency (1), 12-partition topics.
* Transfers are INR 1.00-50.00 between 5000 pre-funded accounts, taken round-robin so the fraud velocity rule never fires.
  The fraud-screening, SAGA, ledger and outbox paths are all exercised; Kong, TLS and a remote network are not.

## Results

Each run lasts `duration` seconds after a 10 s ramp. "Completed" counts transfers that reached `COMPLETED` and were confirmed.

| Users | Duration | Completed transfers | Completed / s (over 70 s) | Submit -> COMPLETED p95 | HTTP p95 / p99 (all requests) | Errors | Ledger invariants |
|---:|---:|---:|---:|---:|---:|---:|---|
| 25 | 60 s | 791 | 11.3 | 0.33 s | 20 ms / 43 ms | 0 % | hold |
| 50 | 60 s | 992 | 14.2 | 1.35 s | 30 ms / 89 ms | 0 % | hold |
| 100 | 60 s | 921 | 13.2 | 2.40 s | 48 ms / 126 ms | 0 % | hold |
| 200 | 120 s | 287 confirmed | - | - | 352 ms / 690 ms | 74 % (see below) | not settled when checked |

(The HTTP latencies are dominated by the cheap `GET` polls, which is why they stay low while end-to-end time grows.)

**Sustainable throughput on this machine is about 13-14 completed transfers per second** (each is one HTTP submit and a
four-step SAGA across fraud, ledger and the outbox relays). Past ~50 concurrent users more load adds latency, not
throughput.

### What happened at 200 users

The run failed its assertions, and that is the useful result.

* `payment-api` kept its promise to protect itself: 97 % of the failed submits were `503 OVERLOADED` from the
  `transfers-write` bulkhead and the rest were `503` on reads, each with `Retry-After`.
* But it accepted work faster than the saga pipeline could finish it. Afterwards 8 312 sagas were `RUNNING` and the backlog
  drained at only ~4 sagas/s, i.e. tens of minutes. **The API's bulkhead limits concurrency at the door; nothing pushes back
  on the size of the downstream saga backlog.** That is the real scaling limit and a candidate for Phase 8 / future work
  (admission control on `saga_active`, or more ledger throughput).
* The post-run ledger check correctly reported "not settled", and the numbers show why it is not corruption: customer
  balances were down 4 648 002 and the in-flight account held exactly +4 648 002; 15 337 610 was held on accounts for
  transfers that had not been captured yet. Money in transit, none created or destroyed. (Re-run after the backlog drained
  to see the invariants hold; I did not wait for it.)

## Where the time goes, and what was fixed

* First profile (10 users, cold JVMs, noisy host): saga steps took 2-15 s. The outbox relay published one row at a time and
  waited for each ack; with 200 ms polling and many rows per second it became the ceiling. Pipelining the batch roughly
  doubled completed transfers on the same host (35 -> 82 in a 50 s run) and cut p95 submit->COMPLETED from 10.6 s to 4.1 s.
* Raising Kafka listener concurrency to 4 did not help and looked worse on the noisy host (ADR-0017). Not adopted.
* The in-flight settlement account is a single hot row by design (ARCHITECTURE section 6.3); it is the most likely reason
  throughput flattens at ~14/s and is where the next improvement (sharding it) would go.

## Reproduce

```bash
export PAYMENTS_JWKS_URI=http://localhost:18080/jwks.json         # a JWKS whose private key you hold
./scripts/start-all.sh
LOADTEST_KEY=/path/to/private-key-pkcs8.pem ./load-test/run.sh 50 60
```

`run.sh` exits non-zero if the Gatling assertions fail (>= 99 % successful requests, submit->COMPLETED p95 < 5 s) or if
customer money, in-flight balance, held funds, debit/credit totals or balance drift differ from before the run, checked both
by the service's trial-balance endpoint and by an independent SQL query.
