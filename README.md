# Payments Orchestration & Ledger Platform

A real-time account-to-account payments engine built the way a bank would build
it: **idempotent intake, SAGA-orchestrated fund movement, an immutable
double-entry ledger, rule-based fraud screening, maker-checker approvals and
end-of-day reconciliation** — with every service an independent Spring Boot
process that can be started directly from the command line.

Identity is delegated to the companion
[User Access Management (UAM)](https://github.com/Rsharma0374/user-access-management)
platform: every service is an OAuth2 resource server that validates RS256
tokens against UAM's JWKS endpoint. Roles (`MAKER`, `CHECKER`, `OPS`, `ADMIN`)
are managed in UAM under the `payments` product.

| Service | Directory | Port | Owns |
|---|---|---|---|
| Payment API | `payment-api/` | `10010` | Transfer intake, idempotency, maker-checker, status queries |
| Orchestrator | `orchestrator/` | `10011` | SAGA state machine, compensation, outbox relay |
| Ledger | `ledger-service/` | `10012` | Accounts, double-entry journal, holds, balances |
| Fraud Screening | `fraud-screening/` | `10013` | Velocity/threshold/sanctions rules, hold queue |
| Reconciliation | `reconciliation/` | `10014` | EOD ledger-vs-settlement matching, breaks report |
| Shared | `common/` | — | Money type, event envelopes, error model, OTel config |

Infrastructure (PostgreSQL 16, Redpanda (Kafka API), Redis 7, Prometheus, Grafana)
runs in Docker Compose from `infra/`. Services run on the host.

Related documents: [`ARCHITECTURE.md`](ARCHITECTURE.md) · [`SECURITY.md`](SECURITY.md)

---

## Table of contents

- [What this provides](#what-this-provides)
- [Repository layout](#repository-layout)
- [Prerequisites](#prerequisites)
- [Quick start](#quick-start)
- [Walk through a payment](#walk-through-a-payment)
- [Failure scenarios](#failure-scenarios)
- [Testing](#testing)
- [Load testing](#load-testing)
- [Observability](#observability)
- [Configuration](#configuration)
- [Building & deployment](#building--deployment)

---

## What this provides

- **Idempotent transfer intake** — `Idempotency-Key` header; replays return the
  original response, conflicting payloads under the same key are rejected (`422`).
- **ISO 20022-aligned request model** — `endToEndId`, debtor/creditor accounts,
  `instructedAmount` in minor units with ISO 4217 currency; no floating point
  anywhere in the money path.
- **Maker-checker** — transfers at or above a configurable threshold wait for a
  `CHECKER` (never the same user as the maker) before execution.
- **SAGA orchestration** — `HOLD_FUNDS → SCREEN → CAPTURE → CREDIT → COMPLETE`
  with explicit compensation (`RELEASE_HOLD`, `REVERSE_CAPTURE`) on any failure.
- **Transactional Outbox** — every state change and its outbound event commit in
  the same database transaction; a relay publishes to Kafka with the idempotent
  producer, so an event is never lost and never duplicated by the publisher.
- **Immutable double-entry ledger** — append-only journal, every entry balances
  to zero, balances derived from postings, optimistic locking on accounts,
  reservations (holds) separate from available balance.
- **Fraud screening** — Kafka Streams velocity windows, amount thresholds,
  sanctions-list matching; `APPROVE` / `HOLD` / `REJECT` decisions with a
  `CHECKER`-reviewed hold queue.
- **Reconciliation** — scheduled end-of-day job matches ledger postings against
  a settlement file, records breaks (missing, duplicate, amount mismatch) and
  exposes a report.
- **Audit trail** — who did what, when, from where, for every state change;
  hash-chained so tampering is detectable.
- **Resilience & observability** — Resilience4j circuit breakers/retries/bulkheads,
  OpenTelemetry traces across HTTP and Kafka hops, Prometheus metrics, Grafana
  dashboards, structured JSON logs with correlation IDs.

---

## Repository layout

```
payments-platform/
├── README.md
├── ARCHITECTURE.md
├── SECURITY.md
├── PROMPT.md                      ← build instructions for a coding agent
├── pom.xml                        ← Maven parent (modules below)
├── common/                        ← shared library (no Spring Boot app)
│   └── src/main/java/com/guardianservices/payments/common/
│       ├── money/                 Money, Currency, MinorUnits
│       ├── events/                EventEnvelope, topic names, schemas
│       ├── errors/                ProblemDetail model, error codes
│       ├── security/              JWT role extraction, product scoping
│       └── telemetry/             correlation id filter, OTel helpers
├── payment-api/
│   └── src/main/java/com/guardianservices/payments/api/
│       ├── transfer/              controller, service, repository, DTOs
│       ├── idempotency/           key store, request hashing
│       ├── approval/              maker-checker workflow
│       └── outbox/
├── orchestrator/
│   └── src/main/java/com/guardianservices/payments/orchestrator/
│       ├── saga/                  state machine, steps, compensation
│       ├── commands/              Kafka command producers
│       ├── replies/               Kafka reply consumers
│       └── outbox/
├── ledger-service/
│   └── src/main/java/com/guardianservices/payments/ledger/
│       ├── account/
│       ├── journal/               entries, postings, invariants
│       ├── hold/                  reservations
│       └── commands/              Kafka command handlers
├── fraud-screening/
│   └── src/main/java/com/guardianservices/payments/fraud/
│       ├── rules/                 velocity, threshold, sanctions
│       ├── streams/               Kafka Streams topology
│       └── holdqueue/
├── reconciliation/
│   └── src/main/java/com/guardianservices/payments/recon/
│       ├── job/                   scheduled EOD run
│       ├── matching/
│       └── report/
├── infra/
│   ├── docker-compose.yml         Postgres, Redpanda, Redis, Prometheus, Grafana
│   ├── postgres/init.sql          one database per service
│   ├── kafka/topics.sh            topic creation with partitions/retention
│   ├── prometheus/prometheus.yml
│   └── grafana/dashboards/
├── load-test/                     Gatling simulations
├── scripts/
│   ├── start-all.sh               starts every service as a background process
│   ├── stop-all.sh
│   └── seed.sh                    sample accounts, rules, sanctions list
└── docs/
    ├── adr/                       architecture decision records
    └── diagrams/
```

Each service module contains its own `src/main/resources/db/migration/`
(Flyway), `application.yml`, `application-dev.yml`, `application-prod.yml`
and `Dockerfile`.

---

## Prerequisites

- **Java 21+** and **Maven 3.9+** (Maven wrapper `./mvnw` included)
- **Docker** and **Docker Compose v2** — for Postgres, Redpanda, Redis, Prometheus, Grafana
- A running **UAM** instance (local on `:10009` or `https://uam.guardianservices.in`)
  with a `payments` product and the roles `MAKER`, `CHECKER`, `OPS`, `ADMIN`
- 16 GB RAM recommended. On an 8 GB machine it runs (this is how it was developed and benchmarked) but swaps under load
  when an IDE and browser are open; leave Prometheus/Grafana/Jaeger off and close other apps for steady numbers

---

## Quick start

### 1. Start infrastructure

```bash
cd infra
docker compose up -d
./kafka/topics.sh            # creates all topics with the right partition counts
```

### 2. Build everything once

```bash
cd ..
./mvnw clean install -DskipTests
```

> **Upgrading an existing Postgres volume?** Each database now has a separate schema-owner role that runs Flyway (ADR-0018).
> A fresh volume gets it from `init.sql`; an older one needs `infra/postgres/upgrade-to-owner-roles.sql` once (it is idempotent):
> `docker exec -i -e PGPASSWORD=... payments-postgres psql -U postgres -v ON_ERROR_STOP=1 < infra/postgres/upgrade-to-owner-roles.sql`

### 3. Start the services (each one directly on the host)

Either one terminal per service:

```bash
./mvnw -pl ledger-service   spring-boot:run -Dspring-boot.run.profiles=dev
./mvnw -pl fraud-screening  spring-boot:run -Dspring-boot.run.profiles=dev
./mvnw -pl orchestrator     spring-boot:run -Dspring-boot.run.profiles=dev
./mvnw -pl payment-api      spring-boot:run -Dspring-boot.run.profiles=dev
./mvnw -pl reconciliation   spring-boot:run -Dspring-boot.run.profiles=dev
```

or all at once as background processes with logs in `logs/`:

```bash
./scripts/start-all.sh dev
./scripts/stop-all.sh
```

Start order matters only for the demo: ledger and fraud first, then the
orchestrator, then the API. In practice every service tolerates the others
being down (commands queue in Kafka; API calls fail fast via circuit breaker).

### 4. Seed sample data

```bash
./scripts/seed.sh            # funds-source account + 20 funded customer accounts (needs OPS_TOKEN and OPS2_TOKEN)
```

### 5. Obtain a token from UAM

UAM (branch `feature/payments-platform-support` of user-access-management) has a `payments` product and the privileged roles
`MAKER`, `CHECKER`, `OPS` and `ADMIN`. Privileged means a UAM super admin grants them and the user needs MFA, so people log in
through the UAM web UI (email, password, CAPTCHA, then TOTP) and the access token it returns is what you pass here:

```bash
TOKEN=...   # from the UAM login (POST /auth-service/v1/auth/login, then /v1/auth/mfa/verify)
```

The reconciliation job is a **service account**: a UAM super admin creates it once and it exchanges its id and secret for
short-lived tokens without CAPTCHA, MFA or a session:

```bash
# once, as a UAM super admin: returns clientId and clientSecret (the secret is shown only this time)
curl -s -X POST http://localhost:10009/auth-service/v1/admin/service-accounts -H "Authorization: Bearer $UAM_SUPER_ADMIN_TOKEN" \
  -H 'Content-Type: application/json' -d '{"productName":"payments","name":"recon","roles":["OPS"]}'
# what reconciliation does (RECON_SERVICE_USERNAME = clientId, RECON_SERVICE_PASSWORD = clientSecret)
curl -s -X POST http://localhost:10009/auth-service/v1/auth/service-token -H 'Content-Type: application/json' \
  -d '{"productName":"payments","username":"<clientId>","password":"<clientSecret>"}' | jq -r .accessToken
```

Every service must be told UAM's JWKS and issuer: `PAYMENTS_JWKS_URI=http://<uam>/auth-service/.well-known/jwks.json` and
`PAYMENTS_ISSUER` = UAM's `auth.jwt.issuer`. The default, `https://uam.guardianservices.in`, is UAM's dev issuer; in production set it
to UAM's `JWT_ISSUER` (`https://kong.guardianservices.in` unless configured otherwise).

### 6. Health

```bash
curl localhost:20010/actuator/health   # management port = service port + 10000; repeat for 20011..20014
curl localhost:20010/actuator/prometheus   # metrics, loopback only (no token); the public port serves no /actuator
```

Swagger UI for each service: `http://localhost:<port>/swagger-ui.html`.

---

## Walk through a payment

```bash
# 1. Maker submits a transfer (idempotent)
curl -X POST localhost:10010/api/v1/transfers \
  -H "Authorization: Bearer $TOKEN" \
  -H "Idempotency-Key: 7c1f2b3e-0d7a-4a7b-9b2d-1a2b3c4d5e6f" \
  -H 'Content-Type: application/json' \
  -d '{
        "endToEndId": "E2E-2026-000123",
        "debtorAccount": "ACC-1001",
        "creditorAccount": "ACC-1002",
        "instructedAmount": { "minorUnits": 250000, "currency": "INR" },
        "remittanceInfo": "Invoice 4471"
      }'
# → 202 Accepted  { "transferId": "...", "status": "PENDING_APPROVAL" }   (≥ threshold)
# → 202 Accepted  { "transferId": "...", "status": "ACCEPTED" }           (< threshold)

# 2. Checker approves (different user, CHECKER role)
curl -X POST localhost:10010/api/v1/transfers/{transferId}/approve \
  -H "Authorization: Bearer $CHECKER_TOKEN"

# 3. Poll status — the orchestrator drives it through the SAGA
curl localhost:10010/api/v1/transfers/{transferId} -H "Authorization: Bearer $TOKEN"
# ACCEPTED → FUNDS_HELD → SCREENED → CAPTURED → CREDITED → COMPLETED
#                      ↘ FRAUD_HOLD (awaiting checker)  ↘ FAILED (compensated)

# 4. Inspect the ledger
curl localhost:10012/api/v1/accounts/ACC-1001/balance -H "Authorization: Bearer $TOKEN"
curl localhost:10012/api/v1/accounts/ACC-1001/statement?from=2026-11-01 -H "Authorization: Bearer $TOKEN"
```

Every response carries `X-Correlation-Id`; search the JSON log files (`logs/*.log`)
with it to follow the payment across all five services.

---

## Failure scenarios

These are the questions you will be asked in a bank interview. Each one has an
integration test under `orchestrator/src/test/.../saga/` that reproduces it.

| Scenario | What happens |
|---|---|
| Credit fails after debit was captured | Orchestrator receives `CreditFailed`, issues `ReverseCapture`; ledger writes a reversing journal entry (never deletes); transfer ends `FAILED` with reason; audit shows both legs |
| Kafka redelivers a command | Every command carries `commandId`; handlers keep a `processed_commands` table and ignore duplicates inside the same transaction as the business write |
| Two requests share an `Idempotency-Key` | Same payload → original `202` replayed. Different payload → `422 IDEMPOTENCY_KEY_REUSED` |
| Orchestrator crashes mid-SAGA | Saga state is in Postgres; on restart a recovery sweep re-issues the last unacknowledged command (commands are idempotent) |
| Ledger service is down | Commands wait in Kafka; `payment-api` status reads continue; nothing is lost |
| Outbox relay crashes after publish, before marking sent | Event is published twice; consumers de-duplicate on `eventId` |
| Fraud service returns `HOLD` | Transfer parks in `FRAUD_HOLD`, funds remain reserved, `CHECKER` releases or rejects from the hold queue |
| Insufficient available balance | `HoldFunds` rejected with `INSUFFICIENT_FUNDS`; no journal entry written; transfer `FAILED` immediately |
| Concurrent debits on one account | Optimistic lock on `account.version`; loser retries up to 3 times with jitter then fails cleanly |
| Settlement file has an amount mismatch | Reconciliation records a `BREAK` of type `AMOUNT_MISMATCH`; `OPS` sees it in the report and in a Grafana alert |

---

## Testing

```bash
./mvnw test                       # unit tests, all modules
./mvnw verify                     # + integration tests (Testcontainers: Postgres, Kafka, Redis)
./mvnw verify -pl payment-api -Pbdd   # Cucumber feature files for the transfer lifecycle
```

- **Unit** — JUnit 5 + Mockito; ledger invariants are property-tested (jqwik).
- **Integration** — Testcontainers spins real Postgres/Kafka/Redis per module;
  tokens are minted with a test RSA key and a stubbed JWKS endpoint (WireMock).
- **Contract** — the event envelope is parsed strictly by every consumer and re-validated on DLQ replay, and each
  cross-service command / reply pair is exercised end to end (`LedgerKafkaFlowIT`, `OrchestratorKafkaFlowIT`, the
  orchestrator's stub participants). There are **no JSON-schema files** yet (see SECURITY.md finding SEC-09).
- **BDD** — Cucumber + REST Assured scenarios: happy path, maker-checker,
  fraud hold, every compensation path.
- **Architecture** — ArchUnit rules in every module: no service imports another service's package, no floating point in
  money code, controllers hold no transactions and never touch repositories. Ledger tables are protected by database
  roles instead (only `ledger_svc` can connect to `ledger_db`, with `INSERT`/`SELECT` on the journal), proven by `JournalGrantsIT`.

Coverage gate: 80 % line coverage on `ledger-service` and `orchestrator`
enforced by JaCoCo in `verify`.

---

## Load testing

The platform must be running (`scripts/start-all.sh`) and trust a signing key you hold. `run.sh` seeds 5000 funded
accounts, runs the Gatling `TransferSimulation`, then re-checks the ledger with plain SQL:

```bash
LOADTEST_KEY=/path/to/private-key-pkcs8.pem ./load-test/run.sh 200 120    # 200 concurrent users, 120 s
```

`LOADTEST_KEY` is the private half of the key whose public JWKS `PAYMENTS_JWKS_URI` points at. Each virtual user loops
*submit -> poll until settled -> confirm COMPLETED*. The run **fails** unless the HTTP assertions hold *and* customer money,
the in-flight account, held funds and balance drift are exactly what they were before. Gatling's report lands in
`load-test/target/gatling/`; measured numbers, and the conditions they were measured under, are in
[`docs/benchmarks.md`](docs/benchmarks.md).

---

## Observability

| Tool | URL | Notes |
|---|---|---|
| Prometheus | `http://localhost:9090` | scrapes `/actuator/prometheus` on all services |
| Grafana | `http://localhost:3000` (admin/admin) | dashboards: *Payments overview*, *SAGA states*, *Ledger*, *Kafka lag* |
| Traces | Jaeger `http://localhost:16686` (compose profile `tracing`) | one trace per transfer across HTTP + Kafka, with a `saga.step.<NAME>` span per step |

```bash
docker compose -f infra/docker-compose.yml --profile tracing up -d jaeger
OTEL_ENABLED=1 ./scripts/start-all.sh        # downloads + SHA-256-verifies the OpenTelemetry agent into .otel/
```

Metrics are scraped from each service's loopback **management port** (public port + 10000, e.g. 20012 for the ledger);
the public port serves no `/actuator`. Operator endpoints (all `OPS`): `GET /api/v1/ledger/trial-balance`,
`GET /api/v1/ops/dlq/{topic}` (+ `/messages`, `POST /replay`), and on every service `GET /api/v1/audit/verify` (walks that service's
hash-chained audit log). Development Kafka is plaintext; production uses SASL/SCRAM + TLS (`infra/kafka/secure-setup.sh`, `infra/kafka/acls.csv`).

Key metrics: `payments_transfers_total{status}`, `saga_step_duration_seconds`,
`ledger_entries_total`, `outbox_lag_seconds`, `fraud_decisions_total{decision}`,
`recon_breaks_total{type}`.

Logs are JSON (Logstash encoder) with `correlationId`, `transferId`, `sagaId`,
`userId`, `product`. Secrets and PANs are redacted by the shared logging filter.

---

## Configuration

Every service reads `application.yml` plus a profile. The important keys:

| Key | Default | Purpose |
|---|---|---|
| `payments.security.jwks-uri` | `http://localhost:10009/auth-service/.well-known/jwks.json` | UAM JWKS |
| `payments.security.issuer` | `https://uam.guardianservices.in` (UAM dev) | required `iss` claim; must equal UAM's issuer |
| `payments.security.product` | `payments` | token must carry this product |
| `payments.approval.threshold-minor-units` | `10000000` (₹1,00,000) | maker-checker threshold |
| `payments.idempotency.ttl` | `24h` | key retention |
| `payments.outbox.poll-interval` | `200ms` | relay cadence |
| `payments.dlq.topics` | per service | source topics whose `.dlq` OPS may inspect / replay |
| `payments.orchestrator.archive-after` | `90d` | finished sagas older than this move to `saga_archive` |
| `payments.fraud.velocity.max-per-minute` | `5` | velocity rule |
| `payments.recon.cron` | `0 30 23 * * *` | EOD schedule |
| `spring.kafka.bootstrap-servers` | `localhost:9092` | |
| `spring.datasource.url` | per service, see `application-dev.yml` | one DB per service |

Secrets (DB passwords, Kafka SASL creds) are never in the repo: dev profile
reads `.env` (see `.env.example`); prod reads environment variables injected by
the host or a secrets manager.

---

## Building & deployment

```bash
./mvnw clean package -DskipTests          # fat JARs in each module's target/
java -jar payment-api/target/payment-api.jar --spring.profiles.active=prod
```

Running "directly on service" (a VM or bare host):

1. Install JDK 21; create two OS users: `payments` (runs the services) and `payments-migrate` (runs schema migrations).
2. Copy the five JARs to `/opt/payments/<service>/`.
3. Install the provided `systemd` units from `scripts/systemd/` (one per service,
   `Restart=always`, environment file at `/etc/payments/<service>.env`, plus the one-shot `payments-migrate@.service` with its
   root-only `/etc/payments/<service>.migrate.env`; variable names in `scripts/systemd/env.example`;
   `scripts/systemd/check-units.sh` verifies the units' structure).
4. Migrate, then start: `sudo systemctl start payments-migrate@<service> && sudo systemctl enable --now payments-<service>`.
   The migration runs the same jar in the `migrate` profile as the schema owner and exits; the services never hold those
   credentials and refuse to start on a pending schema.
5. Put Kong (or NGINX) in front of `payment-api` only — the other four services
   are internal and must not be reachable from outside the host network.

Container images are built from each module's `Dockerfile`. Kubernetes manifests under `infra/k8s/` are optional; they
render with `kubectl kustomize infra/k8s` but have not been run on a cluster.

CI (`Jenkinsfile`): build → unit → integration → SonarQube gate → OWASP
dependency-check → CycloneDX SBOM → package → (on `main`) deploy to the staging
host via SSH.
