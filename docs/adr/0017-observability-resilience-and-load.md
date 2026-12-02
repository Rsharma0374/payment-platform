# ADR-0017: Observability, resilience, DLQ replay, deployment and load (Phase 7)

Status: accepted

## Management endpoints on a separate, loopback-only port
Actuator (health, metrics, prometheus) is served on `public port + 10000` (20010-20014), bound to `127.0.0.1`. The public
port serves **no** `/actuator` at all, not even health (SECURITY A3/A8: Kong must never be able to route to it).
`actuatorSecurityFilterChain` (@Order 1) permits the management port without a token, keeps `health` open and requires
`ADMIN` for anything else, so if someone ever collapses the two ports the sensitive endpoints are still protected.
Prometheus (in Docker) scrapes `host.docker.internal:2001x`; that works on Docker Desktop. Containers and Kubernetes
override `MANAGEMENT_ADDRESS=0.0.0.0` (the kubelet and Prometheus arrive over the pod network) and rely on the
NetworkPolicy in `infra/k8s`. A boxed `Integer` compared with `!=` once made every actuator endpoint anonymous; the
tests (`ManagementPortIT`, `EndpointSecurityIT`) caught it, which is why they assert the negative cases explicitly.

## `DEGRADED` health instead of `DOWN` when Kafka is unreachable
The outbox buffers events while Kafka is away, so the service can still accept and persist work. `OutboxHealthIndicator`
reports `DEGRADED` after consecutive relay failures (ARCHITECTURE section 14), mapped to HTTP 200 so liveness and
readiness stay green and a load balancer does not pull a node that is serving. Alerting is on `outbox_pending` /
`outbox_lag_seconds`, not on the probe.

## Time limits come from the database driver, not a TimeLimiter
Resilience4j's `TimeLimiter` abandons a blocking call but cannot cancel it: the query keeps running and holding its
connection, which is the failure it was meant to prevent. Instead: Hikari `connection-timeout: 2s` and
`spring.jdbc.template.query-timeout: 2s` (verified: a 5 s `pg_sleep` is cancelled at ~2 s). Timeouts and an exhausted
pool map to `503` + `Retry-After` (`ProblemDetailsAdvice`).

## Bulkheads, circuit breaker, retry
* payment-api: semaphore bulkheads `transfers-write` (40), `transfers-read` (100), `approvals` (20) with `max-wait 0`: a
  full bulkhead answers `503 OVERLOADED` + `Retry-After: 1` immediately rather than queueing latency.
* The Redis idempotency cache sits behind the circuit breaker `redis-idempotency`; open means "skip Redis, Postgres is the
  source of truth", so Redis trouble costs speed, never correctness. A corrupt cache entry is not counted as a failure.
* reconciliation to the ledger and UAM: 3 attempts, 200 ms exponential x2 with 50% jitter, only for 5xx/429/408/network
  errors; 4xx is never retried (a wrong password must not be hammered into an account lock-out).

## DLQ inspection and replay (SECURITY A10)
`/api/v1/ops/dlq/{topic}` (stats), `/messages` (peek) and `POST /replay`, `OPS` only, in `common`, switched on per service
by `payments.dlq.topics`, the whitelist of **source** topics that service consumes (anything else is a 404, so the API
cannot be used to read or write arbitrary topics). Peeks pass the value through the log redaction filter and truncate it.
Replay re-validates the envelope (size, required fields, `payload` is an object) and republishes only valid messages
to the *original* topic with `x-replayed-by` / `x-replayed-from` headers; invalid ones stay in the DLQ and are reported.
It is bounded (`max-replay` 100), logged, and written to `payments.audit` through the outbox as `DlqReplayed`. Replay is
safe to repeat because every consumer de-duplicates on command / event id. Peek and replay read with a fresh,
group-less consumer, so they never disturb offsets of the real consumers.

## Outbox relay: pipelined publishing, trace context carried in the row
Profiling the first load run showed the relay as the ceiling: it sent one row, waited for its ack, and issued one `UPDATE`
per row. It now sends the whole batch, awaits the acks in order and marks the batch with one `UPDATE`. The idempotent
producer keeps per-partition order, and failure semantics are unchanged (the batch transaction rolls back and is re-sent;
consumers de-duplicate). Same 50-user, 60 s run: 35 -> 82 completed transfers while the host was loaded; p95
submit-to-completed 10.6 s -> 4.1 s. The row also stores the W3C `traceparent` of the request / message that wrote it and
the relay makes that context current while sending, so one transfer is a single trace across four services instead of one
fragment per hop.

## Tracing
The OpenTelemetry Java agent is opt-in (`OTEL_ENABLED=1 scripts/start-all.sh`); the jar is downloaded from Maven Central and
refused unless its SHA-256 matches the pinned value. Metrics and logs exporters are off (Prometheus and the JSON logs own
those). The orchestrator adds one span `saga.step.<NAME>` per finished step with `saga.id`, `transfer.id` and the outcome,
started at the persisted `started_at`, so it is right even if the reply is handled after a restart. Without the agent
`GlobalOpenTelemetry` is a no-op. Jaeger all-in-one is a compose profile (`tracing`) with OTLP on 14317/14318 (4317/4318
are commonly taken by another collector) and a capped in-memory store: the first version was OOM-killed at 384 MB.

## Saga archive
Nightly (02:30), COMPLETED and FAILED sagas older than 90 days move with their steps to `saga_archive` /
`saga_steps_archive` in short batches (`FOR UPDATE SKIP LOCKED`). `COMPENSATION_FAILED` is never archived: it still needs
an operator. The archive tables are copies of the originals without the foreign key.

## Ledger trial balance
`GET /api/v1/ledger/trial-balance` (OPS) returns, per currency, debit and credit totals, net posted balance (must be 0 because
posted = SUM(CR) - SUM(DR)), customer total, held total versus ACTIVE holds, in-flight balance, and the accounts whose
cached balance has drifted, in one REPEATABLE READ snapshot. `balanced` is false if any of those disagree. The load test
uses it as its oracle and an independent SQL check repeats the same arithmetic.

## Load test
Closed workload (`users` concurrent virtual users each looping submit -> poll -> confirm COMPLETED) so the offered load
adapts to the system instead of piling up. Debtors come round-robin from a pre-seeded pool of 5000 funded accounts, so no
debtor trips the fraud velocity rule (5/min) and the test measures the transfer path, not the hold queue. The pass
criteria are the HTTP assertions **and** that customer money, in-flight balance, holds and drift are exactly what they
were before. It is a standalone Maven project (not a reactor module), so `./mvnw verify` never starts it.

## Deployment artifacts
systemd units (hardened, `SuccessExitStatus=143`, `TimeoutStopSec=45` > Spring's 30 s drain, secrets from
`/etc/payments/<svc>.env`) are the primary target and are structure-checked by `scripts/systemd/check-units.sh`, which the
Jenkinsfile runs. Kubernetes manifests are optional and have only been rendered (`kubectl kustomize`), not run. Writing
them exposed two real bugs, fixed here: every Dockerfile `HEALTHCHECK` still probed the public port after the management
port move, and containers bound loopback only.

## Tried and not adopted
Raising `spring.kafka.listener.concurrency` from 1 to 4 (12 partitions would allow it) did **not** help on the 8-core / 8 GB
benchmark host: in two runs it completed fewer transfers than the single-threaded baseline measured under the same
load (the host was noisy, so this is a tendency, not a measurement). The likely cause, not verified, is that the in-flight
settlement account is one row every transfer locks (ARCHITECTURE section 6.3), so more consumer threads wait on that lock
while competing for CPU. Left at 1; revisit on a quiet host, ideally with a sharded in-flight account.
