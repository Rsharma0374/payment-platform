# Architecture

This document is the source of truth for how the Payments Orchestration &
Ledger Platform is built. When code and this document disagree, fix one of
them in the same pull request.

---

## Table of contents

1. [Goals and non-goals](#1-goals-and-non-goals)
2. [System context](#2-system-context)
3. [Services](#3-services)
4. [Money](#4-money)
5. [Transfer lifecycle and SAGA](#5-transfer-lifecycle-and-saga)
6. [Ledger model](#6-ledger-model)
7. [Messaging](#7-messaging)
8. [Idempotency](#8-idempotency)
9. [Fraud screening](#9-fraud-screening)
10. [Maker-checker](#10-maker-checker)
11. [Reconciliation](#11-reconciliation)
12. [Data ownership and schemas](#12-data-ownership-and-schemas)
13. [Identity and authorization](#13-identity-and-authorization)
14. [Resilience](#14-resilience)
15. [Observability](#15-observability)
16. [Module structure and code conventions](#16-module-structure-and-code-conventions)
17. [Runtime topology](#17-runtime-topology)
18. [Architecture decision records](#18-architecture-decision-records)

---

## 1. Goals and non-goals

**Goals**

- Money never appears or disappears: every ledger entry balances, every failed
  step is compensated, every event is delivered at least once and processed at
  most once.
- Any service can crash at any point and the system converges to a consistent
  state without manual intervention.
- Every state change is attributable to a user, a time, a correlation ID and a
  reason.
- A single engineer can run the whole platform on a laptop and a single VM can
  run it in "production".

**Non-goals**

- Real scheme connectivity (UPI, NEFT, SWIFT). The settlement file is simulated.
- Multi-currency FX. Debtor and creditor must share a currency; the model
  carries currency so FX can be added later.
- A customer-facing UI. The API is the product; a thin ops dashboard may be
  added later and would consume the same endpoints.

---

## 2. System context

```
                 ┌────────────────────┐          ┌────────────────────┐
   Maker/Checker │   UAM (identity)   │  JWKS    │  Ops / Grafana     │
   Ops users ───▶│ uam.guardianservices.in │◀───┐    │                    │
                 └────────────────────┘    │    └─────────▲──────────┘
                           │ RS256 JWT     │              │ metrics / traces
                           ▼               │              │
     Kong ────▶ ┌──────────────┐     ┌─────┴────────┐  ┌──┴───────────────┐
   (edge only)  │ payment-api  │────▶│ orchestrator │  │ reconciliation   │
                └──────┬───────┘     └──────┬───────┘  └──────┬───────────┘
                       │  Kafka (commands / replies / events)  │
          ┌────────────┼────────────────────┼──────────────────┼──────────┐
          ▼            ▼                    ▼                  ▼          │
   ┌──────────────┐ ┌──────────────┐ ┌──────────────┐  ┌──────────────┐   │
   │ ledger       │ │ fraud        │ │ audit topic  │  │ settlement   │   │
   │ service      │ │ screening    │ │ (append)     │  │ file (S3/fs) │   │
   └──────┬───────┘ └──────┬───────┘ └──────────────┘  └──────────────┘   │
          ▼                ▼                                              │
     Postgres         Postgres + Redis                                    │
     (ledger_db)      (fraud_db)         ◀──── one database per service ──┘
```

Only `payment-api` is exposed through the gateway. All other services are
reachable solely over Kafka and, for their own read APIs, from the host network.

---

## 3. Services

| Service | Responsibility | Talks to | Never does |
|---|---|---|---|
| **payment-api** | Validate and accept transfers; enforce idempotency; run maker-checker; expose status and history; publish `TransferAccepted` via outbox | Postgres (`payments_db`), Redis, Kafka (produce), UAM JWKS | Touch ledger tables; call other services over HTTP |
| **orchestrator** | Own the SAGA state machine per transfer; send commands; consume replies; compensate; recover after crash | Postgres (`saga_db`), Kafka (produce/consume) | Hold business data beyond saga state; make fraud or ledger decisions |
| **ledger-service** | Accounts, holds, journal entries, postings, balances, statements; enforce double-entry invariants; handle ledger commands idempotently | Postgres (`ledger_db`), Kafka (consume commands / produce replies) | Accept writes from any path other than commands and its own admin API |
| **fraud-screening** | Evaluate rules on `ScreenTransfer` commands; maintain velocity state in Kafka Streams/Redis; manage hold queue | Postgres (`fraud_db`), Redis, Kafka | Move money |
| **reconciliation** | Scheduled EOD match of ledger postings vs settlement file; persist breaks; report | Postgres (`recon_db`), ledger read API, settlement file source | Modify ledger data |
| **common** | Library: `Money`, event envelope and topic constants, error model, security helpers, telemetry filters | — | Contain Spring Boot application code or any service-specific logic |

Each service is a separate Maven module with its own `main()`, `application.yml`,
Flyway migrations and Dockerfile. There is no shared database and no shared
JPA entity.

---

## 4. Money

```java
public record Money(long minorUnits, Currency currency) {
    public Money { Objects.requireNonNull(currency); }
    public Money plus(Money o)  { requireSame(o); return new Money(Math.addExact(minorUnits, o.minorUnits), currency); }
    public Money minus(Money o) { requireSame(o); return new Money(Math.subtractExact(minorUnits, o.minorUnits), currency); }
    public boolean isNegative() { return minorUnits < 0; }
}
```

- Amounts are `long` minor units (paise, cents). `double`/`float` are banned by
  an ArchUnit rule in every module.
- `Math.addExact` so overflow throws instead of wrapping.
- Currency is ISO 4217; scale comes from the currency (`INR` = 2, `JPY` = 0)
  and is applied only at the API boundary for display.
- Database columns: `amount_minor BIGINT NOT NULL`, `currency CHAR(3) NOT NULL`.

---

## 5. Transfer lifecycle and SAGA

### 5.1 Transfer states (owned by `payment-api`)

```
                         ┌──────────────────┐
  POST /transfers ──────▶│ PENDING_APPROVAL │──reject──▶ REJECTED
         │               └────────┬─────────┘
         │ (< threshold)          │ approve (CHECKER ≠ MAKER)
         ▼                        ▼
      ACCEPTED ◀──────────────────┘
         │ TransferAccepted event
         ▼
   ┌─────────────────────────── orchestrator-driven ────────────────────────────┐
   │ FUNDS_HELD → SCREENED → CAPTURED → CREDITED → COMPLETED                     │
   │      │           │          │          │                                   │
   │      │           ├─HOLD───▶ FRAUD_HOLD ──release──▶ (continues at CAPTURE) │
   │      │           │                     └─reject───▶ FAILED (hold released) │
   │      ▼           ▼          ▼          ▼                                   │
   │   FAILED      FAILED     FAILED     FAILED  (each via compensation)        │
   └────────────────────────────────────────────────────────────────────────────┘
```

`payment-api` is the only writer of `transfer.status`; it updates it by
consuming `TransferStatusChanged` events from the orchestrator. Clients read
status from `payment-api` only.

### 5.2 SAGA (orchestration style, owned by `orchestrator`)

One saga row per transfer: `saga_id`, `transfer_id`, `current_step`, `status`,
`last_command_id`, `last_command_sent_at`, `attempts`, `version`.

| Step | Command → topic | Success reply | Failure reply | Compensation |
|---|---|---|---|---|
| 1 `HOLD_FUNDS` | `HoldFunds` → `ledger.commands` | `FundsHeld` | `HoldRejected` (insufficient funds, account frozen) | — (nothing to undo) |
| 2 `SCREEN` | `ScreenTransfer` → `fraud.commands` | `ScreeningApproved` | `ScreeningRejected` / `ScreeningHeld` | `ReleaseHold` |
| 3 `CAPTURE` | `CaptureHold` → `ledger.commands` | `HoldCaptured` (debit posted) | `CaptureFailed` | `ReleaseHold` |
| 4 `CREDIT` | `CreditAccount` → `ledger.commands` | `AccountCredited` | `CreditFailed` | `ReverseCapture` (reversing entry on debtor) |
| 5 `COMPLETE` | — | emits `TransferCompleted` | — | — |

Rules:

- Every command carries `commandId` (UUID v7), `sagaId`, `transferId`,
  `correlationId`, `issuedAt`. Replies echo `commandId`.
- A step transition and the outbox row for the next command are written in one
  transaction (see §7.2).
- Compensation runs the steps backwards from the failed step. Compensation
  commands are themselves idempotent and retried until acknowledged.
- A **recovery sweeper** runs every 30 s: any saga with
  `last_command_sent_at < now() - 60s` and no reply has its last command
  re-published. Because handlers are idempotent on `commandId`, this is safe.
- Sagas are never deleted; terminal ones are archived to `saga_archive` after
  90 days.

### 5.3 Why orchestration instead of choreography

The flow has five ordered steps, two of them with human pauses (maker-checker,
fraud hold) and multi-step compensation. A single explicit state machine is
easier to reason about, test, recover and explain than five services each
reacting to the previous one's events. See ADR-003.

---

## 6. Ledger model

### 6.1 Tables (`ledger_db`)

```sql
accounts (
  account_id        TEXT PRIMARY KEY,          -- e.g. ACC-1001
  owner_ref         TEXT NOT NULL,             -- UAM user id or external customer ref
  currency          CHAR(3) NOT NULL,
  type              TEXT NOT NULL,             -- CUSTOMER | SETTLEMENT | FEES | SUSPENSE
  status            TEXT NOT NULL,             -- ACTIVE | FROZEN | CLOSED
  posted_balance    BIGINT NOT NULL DEFAULT 0, -- sum of postings (cache, verified by invariant job)
  held_balance      BIGINT NOT NULL DEFAULT 0, -- sum of active holds
  version           BIGINT NOT NULL DEFAULT 0, -- optimistic lock
  created_at, updated_at
)

holds (
  hold_id, account_id, amount_minor, currency, transfer_id,
  status            TEXT NOT NULL,             -- ACTIVE | CAPTURED | RELEASED
  created_at, resolved_at
)

journal_entries (
  entry_id          UUID PRIMARY KEY,
  transfer_id       TEXT,
  kind              TEXT NOT NULL,             -- TRANSFER | REVERSAL | FEE | ADJUSTMENT
  reverses_entry_id UUID REFERENCES journal_entries,
  description       TEXT,
  posted_at         TIMESTAMPTZ NOT NULL,
  created_by        TEXT NOT NULL,             -- user id or 'system:orchestrator'
  command_id        UUID UNIQUE NOT NULL       -- idempotency
)

postings (
  posting_id        BIGSERIAL PRIMARY KEY,
  entry_id          UUID NOT NULL REFERENCES journal_entries,
  account_id        TEXT NOT NULL REFERENCES accounts,
  direction         CHAR(2) NOT NULL,          -- DR | CR
  amount_minor      BIGINT NOT NULL CHECK (amount_minor > 0),
  currency          CHAR(3) NOT NULL,
  seq               INT NOT NULL,
  UNIQUE (entry_id, seq)
)

processed_commands (command_id UUID PRIMARY KEY, processed_at TIMESTAMPTZ)
```

### 6.2 Invariants (each has a test)

1. For every `journal_entry`, `SUM(DR amounts) = SUM(CR amounts)`. Enforced by
   a deferred constraint trigger and checked again in the service before commit.
2. `journal_entries` and `postings` have no `UPDATE` or `DELETE` grants for the
   application role. Corrections are new reversing entries.
3. `accounts.posted_balance = SUM(CR) - SUM(DR)` for that account. A nightly
   job recomputes and raises `ledger_balance_drift_total` if any differ.
4. `available = posted_balance - held_balance ≥ 0` for `CUSTOMER` accounts.
   `HoldFunds` rejects if the hold would violate this.
5. One `command_id` produces at most one journal entry (`UNIQUE`).

### 6.3 Command handling

```
HoldFunds       → SELECT account FOR UPDATE (or optimistic version check)
                  check available ≥ amount → INSERT hold, UPDATE held_balance
CaptureHold     → hold ACTIVE→CAPTURED; INSERT entry (DR debtor, CR SETTLEMENT-IN-FLIGHT)
CreditAccount   → INSERT entry (DR SETTLEMENT-IN-FLIGHT, CR creditor)
ReleaseHold     → hold → RELEASED, UPDATE held_balance
ReverseCapture  → INSERT entry kind=REVERSAL reversing the capture entry
```

Using an in-flight settlement account between debit and credit means the books
balance at every intermediate step and a crash between CAPTURE and CREDIT leaves
money visibly parked, not missing.

Concurrency: optimistic locking on `accounts.version`; on
`OptimisticLockException` the handler retries up to 3 times with jitter, then
replies with a failure. Hot accounts (settlement) use `SELECT … FOR UPDATE`
instead to avoid retry storms.

---

## 7. Messaging

### 7.1 Topics

| Topic | Partitions | Key | Producer → Consumer | Retention |
|---|---|---|---|---|
| `payments.transfer.events` | 12 | `transferId` | payment-api → orchestrator, audit | 7 d |
| `payments.saga.commands.ledger` | 12 | `transferId` | orchestrator → ledger | 7 d |
| `payments.saga.commands.fraud` | 12 | `transferId` | orchestrator → fraud | 7 d |
| `payments.saga.replies` | 12 | `transferId` | ledger, fraud → orchestrator | 7 d |
| `payments.transfer.status` | 12 | `transferId` | orchestrator → payment-api | 7 d |
| `payments.fraud.holdqueue` | 3 | `transferId` | fraud → fraud (streams) | 30 d |
| `payments.audit` | 6 | `transferId` | all → audit sink | 365 d, compacted off |
| `*.dlq` | same | same | consumer on poison message | 30 d |

Keying by `transferId` guarantees per-transfer ordering end to end.

### 7.2 Transactional outbox

Every service that produces events has an `outbox` table:

```sql
outbox (id BIGSERIAL, event_id UUID UNIQUE, topic TEXT, key TEXT,
        payload JSONB, headers JSONB, created_at, published_at NULL)
```

- Business write + `INSERT INTO outbox` happen in one DB transaction.
- A relay (`@Scheduled(fixedDelay=200ms)`, single instance via
  `SELECT … FOR UPDATE SKIP LOCKED`) publishes unpublished rows with the Kafka
  **idempotent producer** (`enable.idempotence=true`, `acks=all`) and sets
  `published_at`.
- Delivery is therefore *at least once*; consumers de-duplicate on `event_id`
  / `command_id` within their own transaction (`processed_commands`).
- Polling rather than Debezium because the platform must run on a plain host
  without CDC infrastructure (ADR-004). Swapping to Debezium changes only the
  relay.

### 7.3 Event envelope

```json
{
  "eventId": "018f…", "type": "FundsHeld", "version": 1,
  "occurredAt": "2026-11-13T06:40:00Z",
  "correlationId": "…", "causationId": "<commandId>",
  "sagaId": "…", "transferId": "…",
  "producer": "ledger-service",
  "payload": { }
}
```

Schemas live in `common/src/main/resources/schemas/*.json` and are validated in
contract tests. Breaking changes bump `version` and add a new consumer branch;
old versions are kept for the retention period.

### 7.4 Consumer settings

`isolation.level=read_committed`, manual ack after the DB transaction commits,
`max.poll.records=50`, one consumer group per service. A message that fails
three times with a non-retryable error goes to the DLQ with the exception in
headers; an `OPS` endpoint can replay DLQ messages.

---

## 8. Idempotency

`POST /api/v1/transfers` requires `Idempotency-Key` (UUID, scoped to the
authenticated user + product).

```
idempotency_keys (key TEXT, user_id TEXT, product TEXT, request_hash TEXT,
                  response_status INT, response_body JSONB, created_at,
                  PRIMARY KEY (key, user_id, product))
```

1. Compute SHA-256 of the canonical JSON body.
2. `INSERT … ON CONFLICT DO NOTHING RETURNING *` in the same transaction as the
   transfer insert.
3. Conflict + same hash → replay stored response (`202`, header
   `Idempotent-Replay: true`).
4. Conflict + different hash → `422 IDEMPOTENCY_KEY_REUSED`.
5. Conflict + stored row has no response yet (concurrent in-flight) →
   `409 REQUEST_IN_PROGRESS`.

Redis caches key→response for the fast path; Postgres is the source of truth.
Keys expire after 24 h.

---

## 9. Fraud screening

Rules are rows in `fraud_db.rules` (`type`, `params JSONB`, `action`,
`enabled`, `priority`). Default set:

| Rule | Logic | Action |
|---|---|---|
| `VELOCITY_COUNT` | > 5 transfers from one debtor in 60 s (Kafka Streams tumbling window on `transfer.events`) | `HOLD` |
| `VELOCITY_AMOUNT` | > ₹5,00,000 cumulative from one debtor in 24 h (Redis sorted set) | `HOLD` |
| `SINGLE_AMOUNT` | ≥ ₹10,00,000 | `HOLD` |
| `SANCTIONS` | creditor name/account fuzzy-matches (Jaro-Winkler ≥ 0.92) a row in `sanctions_list` | `REJECT` |
| `NEW_BENEFICIARY_HIGH_VALUE` | first transfer to this creditor and ≥ ₹1,00,000 | `HOLD` |

Evaluation order is by `priority`; the first `REJECT` wins, otherwise the
strongest action. Every decision is persisted with the rules that fired
(`decisions` table) and emitted as `ScreeningApproved | ScreeningHeld |
ScreeningRejected`.

**Hold queue**: `GET /api/v1/fraud/holds` (`CHECKER`, `OPS`), `POST
…/{id}/release` and `…/{id}/reject`. Release re-emits `ScreeningApproved` with
`releasedBy`; the orchestrator resumes at `CAPTURE`.

---

## 10. Maker-checker

- Threshold `payments.approval.threshold-minor-units`.
- `POST /transfers` by `MAKER` above threshold → `PENDING_APPROVAL`; the
  transfer is stored but no event is emitted.
- `POST /transfers/{id}/approve|reject` requires `CHECKER` and
  `checker.userId != transfer.makerUserId` (enforced server-side, not just in
  UI). Approval writes `approvals` row + outbox `TransferAccepted` atomically.
- Pending approvals expire after 24 h (`EXPIRED`), configurable.
- Four-eyes is also applied to fraud-hold release and to manual ledger
  adjustments (`ADJUSTMENT` entries need two `OPS` users).

---

## 11. Reconciliation

- Runs at `payments.recon.cron` (default 23:30) and on demand (`OPS`).
- Inputs: ledger postings for the day on `SETTLEMENT` accounts (ledger read
  API, paged) and the settlement file `settlement-YYYY-MM-DD.csv`
  (`endToEndId, amountMinor, currency, status`) from S3 or `infra/settlement/`.
- Matching key: `endToEndId`. Outcomes: `MATCHED`, `MISSING_IN_SETTLEMENT`,
  `MISSING_IN_LEDGER`, `AMOUNT_MISMATCH`, `DUPLICATE_IN_SETTLEMENT`.
- Breaks persist in `recon_db.breaks` with `status` (`OPEN`, `INVESTIGATING`,
  `RESOLVED`) and a free-text resolution; resolving requires `OPS`.
- Report: `GET /api/v1/recon/runs/{date}` → totals, break list, CSV export.
- Metric `recon_breaks_total{type}`; Grafana alert if > 0 after a run.

---

## 12. Data ownership and schemas

| Database | Owner | Notable tables |
|---|---|---|
| `payments_db` | payment-api | `transfers`, `approvals`, `idempotency_keys`, `outbox`, `audit_log` |
| `saga_db` | orchestrator | `sagas`, `saga_steps`, `outbox`, `processed_replies` |
| `ledger_db` | ledger-service | `accounts`, `holds`, `journal_entries`, `postings`, `processed_commands`, `outbox` |
| `fraud_db` | fraud-screening | `rules`, `sanctions_list`, `decisions`, `holds`, `processed_commands`, `outbox` |
| `recon_db` | reconciliation | `runs`, `breaks` |

All in one Postgres instance for dev (`infra/postgres/init.sql` creates five
databases and five roles); separate instances are a config change. Flyway
migrations are per service and run on startup; `ddl-auto` is `validate`.

The audit log is hash-chained: each row stores `sha256(prev_hash || row)`.
A verification endpoint walks the chain and reports the first broken link.

---

## 13. Identity and authorization

- UAM issues RS256 JWTs. Each service is a `spring-boot-starter-oauth2-resource-server`
  configured with `jwk-set-uri` (UAM `/.well-known/jwks.json`) and required
  `iss`. JWKS is cached and refreshed on unknown `kid`.
- The token's `product` claim must equal `payments`; roles are read from the
  `roles` claim and mapped to `ROLE_MAKER` etc. (`common/security`).
- Method security (`@PreAuthorize`) on every controller method; there is no
  permit-all endpoint except `/actuator/health` and `/swagger-ui/**` in `dev`.
- Service-to-service traffic is Kafka only; there are no service-to-service
  HTTP calls that would need client credentials. Reconciliation's read of the
  ledger uses a dedicated UAM service account with `OPS` role.
- Kong in front of `payment-api` terminates TLS, applies per-user rate limits
  (Redis) and strips inbound `X-Forwarded-*` headers.

---

## 14. Resilience

| Concern | Mechanism |
|---|---|
| Downstream DB slow | Resilience4j time limiter 2 s on repository calls in API paths; bulkhead per controller |
| Kafka unavailable | Outbox buffers; relay backs off exponentially (200 ms → 30 s); health goes `DEGRADED` not `DOWN` |
| Poison messages | 3 retries with backoff → DLQ; consumer keeps moving |
| Orchestrator crash | Saga state in DB; sweeper re-issues last command |
| Duplicate delivery | `processed_commands` / `event_id` de-dup in-transaction |
| Thundering retries | Jittered backoff everywhere; optimistic lock retry capped at 3 |
| Hot settlement account | Pessimistic lock on that row only |
| Graceful shutdown | `server.shutdown=graceful`, Kafka listeners stop polling, in-flight DB tx complete, 30 s budget |

Circuit-breaker and retry state are exported as metrics and shown on the
*Payments overview* dashboard.

---

## 15. Observability

- **Correlation**: `X-Correlation-Id` accepted or generated at `payment-api`,
  propagated via Kafka headers and MDC in every service.
- **Tracing**: OpenTelemetry Java agent attached at startup
  (`-javaagent:opentelemetry-javaagent.jar`); Kafka producer/consumer and JDBC
  spans are automatic; SAGA steps add custom spans `saga.step.<name>`.
- **Metrics**: Micrometer → `/actuator/prometheus`. Custom:
  `payments_transfers_total{status}`, `saga_step_duration_seconds{step}`,
  `saga_active`, `outbox_pending`, `outbox_lag_seconds`,
  `ledger_entries_total{kind}`, `ledger_balance_drift_total`,
  `fraud_decisions_total{decision,rule}`, `recon_breaks_total{type}`,
  `kafka_consumer_lag` (from client metrics).
- **Logs**: JSON via Logstash encoder; fields `service`, `correlationId`,
  `transferId`, `sagaId`, `userId`, `commandId`. A shared redaction filter
  masks tokens, account numbers beyond last 4, and anything under `secret*`.
- **Dashboards** in `infra/grafana/dashboards/` are provisioned on start.

---

## 16. Module structure and code conventions

- Package root `com.guardianservices.payments.<service>`; inside, packages are
  **by feature** (`transfer/`, `idempotency/`), each with `controller`,
  `service`, `repository`, `dto` as needed — the same layout as UAM.
- Controllers are thin; services own transactions (`@Transactional` on the
  service method that writes business row + outbox).
- Entities are not returned from controllers; MapStruct maps to DTOs.
- Errors use RFC 9457 Problem Details with a stable `code`
  (`INSUFFICIENT_FUNDS`, `IDEMPOTENCY_KEY_REUSED`, …) defined in `common/errors`.
- ArchUnit rules in every module: no cross-service package imports, no
  `double`/`float` in `money`-tagged packages, no `@Transactional` on
  controllers, repositories only called from services.
- Lombok for boilerplate, records for DTOs and events, `UUID v7` for IDs.
- Checkstyle, PMD, SpotBugs, OWASP dependency-check and CycloneDX run in
  `verify` as in UAM.

---

## 17. Runtime topology

**Dev (laptop)**: `infra/docker-compose.yml` (Postgres, Redpanda single
node, Redis, Prometheus, Grafana) + five JVMs on the host via
`scripts/start-all.sh`.

**Single VM ("directly on service")**: same compose for infra (or managed
Postgres/Kafka), five `systemd` units, Kong in front of `payment-api`.
Each service is independently restartable; all are stateless apart from their
database.

**Scaling path**: every service can run N instances. Kafka consumer groups
spread partitions; the outbox relay uses `SKIP LOCKED` so multiple relays are
safe; `payment-api` is fully stateless. Kubernetes manifests in `infra/k8s/`
are optional.

---

## 18. Architecture decision records

ADRs live in `docs/adr/` as `NNNN-title.md` (context, decision, consequences).

| ADR | Decision |
|---|---|
| 0001 | Monorepo with Maven multi-module; one deployable per module |
| 0002 | Money as `long` minor units + ISO 4217; floating point banned |
| 0003 | SAGA orchestration (central state machine) over choreography |
| 0004 | Polling transactional outbox instead of Debezium CDC |
| 0005 | Database per service in one Postgres instance for dev/single-VM |
| 0006 | Delegate identity to UAM via JWKS; no local user store |
| 0007 | In-flight settlement account between debit and credit |
| 0008 | Kafka Streams for velocity windows; Redis for 24 h aggregates |
| 0009 | Hash-chained audit log in each service's own DB plus `payments.audit` topic |
| 0010 | Run on host processes / systemd first; containers and K8s optional |
