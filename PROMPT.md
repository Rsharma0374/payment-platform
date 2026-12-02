# Build prompt — Payments Orchestration & Ledger Platform

Paste the block below into Claude Code (or any coding agent) from inside an
empty folder that already contains `README.md`, `ARCHITECTURE.md` and
`SECURITY.md`. Run the phases one at a time; commit after each phase.

---

```
You are building the "Payments Orchestration & Ledger Platform" described in
README.md, ARCHITECTURE.md and SECURITY.md in this folder. Read all three
completely before writing any code. They are the specification; do not
invent a different design. If something is ambiguous, choose the option that
is simplest to run as plain JVM processes on one host and record the choice
as an ADR in docs/adr/.

## Context
- Language/stack: Java 21, Spring Boot 3.4.x, Maven multi-module, PostgreSQL 16,
  Apache Kafka 3.x (KRaft), Redis 7, Flyway, Spring Kafka, Kafka Streams,
  Resilience4j, Micrometer/OpenTelemetry, Testcontainers, REST Assured,
  Cucumber, ArchUnit, Gatling, Lombok, MapStruct, springdoc-openapi.
- Package root: com.guardianservices.payments.<service>, packages by feature,
  same conventions as https://github.com/Rsharma0374/user-access-management
  (controller/service/repository/dto per feature, Problem Details errors,
  Checkstyle/PMD/SpotBugs/OWASP/CycloneDX in `verify`).
- Identity: every service is an OAuth2 resource server validating RS256 JWTs
  against the UAM JWKS endpoint; roles MAKER, CHECKER, OPS, ADMIN; token must
  carry product=payments. For tests, generate an RSA key pair and serve the
  JWKS from WireMock.
- Money: `long` minor units + ISO 4217; never double/float; enforce with ArchUnit.
- Services and ports: payment-api 10010, orchestrator 10011, ledger-service
  10012, fraud-screening 10013, reconciliation 10014, plus a `common` library.
- Infra (Postgres, Kafka, Redis, Prometheus, Grafana) runs in
  infra/docker-compose.yml; services run on the host with
  `./mvnw -pl <module> spring-boot:run` and via scripts/start-all.sh.

## Non-negotiable rules
1. One database per service; no shared entities; no cross-service package
   imports (ArchUnit test must fail otherwise).
2. Every business write that produces an event writes the event to that
   service's `outbox` table in the same transaction. A polling relay publishes
   with the Kafka idempotent producer.
3. Every Kafka command/event handler de-duplicates on commandId/eventId inside
   the same DB transaction as its business write.
4. journal_entries and postings are append-only: the application DB role has
   no UPDATE/DELETE grant, and a test proves it.
5. Every journal entry balances (sum DR = sum CR) — enforced in code and by a
   DB constraint trigger.
6. POST /api/v1/transfers requires an Idempotency-Key with the exact semantics
   in ARCHITECTURE.md §8.
7. Maker ≠ checker, enforced in the service layer on the token `sub`.
8. Default-deny security; a test asserts no endpoint is reachable without a
   token except /actuator/health.
9. Logs are JSON with correlationId/transferId/sagaId; the redaction filter
   from SECURITY.md A7 is in `common` and unit-tested.
10. Do not skip tests to make a phase "pass". Each phase ends with
    `./mvnw verify` green.

## Phases — do them in order, stop after each and summarise what was built,
## how to run it, and what tests prove it.

### Phase 1 — Skeleton and infrastructure
- Parent pom.xml with modules: common, payment-api, orchestrator,
  ledger-service, fraud-screening, reconciliation. Maven wrapper. Dependency
  management for everything listed above. Checkstyle/PMD/SpotBugs/OWASP/
  CycloneDX/JaCoCo plugins configured in the parent.
- infra/docker-compose.yml (postgres:16-alpine with init.sql creating five
  DBs and five roles; kafka KRaft single node; redis:7-alpine; prometheus;
  grafana with provisioned datasource). infra/kafka/topics.sh creating the
  topics in ARCHITECTURE.md §7.1.
- common: Money record (+ tests incl. overflow), EventEnvelope, topic
  constants, Problem Details error model and @ControllerAdvice, correlation-id
  filter, JWT role converter (product + roles claims), redaction filter.
- Each service: Spring Boot main, application.yml + dev/prod profiles,
  actuator + prometheus, springdoc, OAuth2 resource server config with
  default-deny, Flyway V1 creating its own tables from ARCHITECTURE.md §6/§12,
  outbox table + relay, processed_commands table, Dockerfile.
- scripts/start-all.sh, stop-all.sh, seed.sh (seed is a placeholder for now).
- ArchUnit tests in every module for the rules above.
- Deliverable: `docker compose up -d`, `./mvnw verify`, and all five services
  start and report UP.

### Phase 2 — Ledger service
- Entities/tables: accounts, holds, journal_entries, postings,
  processed_commands, outbox. Grants per SECURITY.md A5.
- Command handlers (Kafka consumer on payments.saga.commands.ledger):
  HoldFunds, CaptureHold, CreditAccount, ReleaseHold, ReverseCapture — each
  idempotent, each replying on payments.saga.replies via outbox.
- In-flight settlement account pattern (ARCHITECTURE.md §6.3).
- Optimistic locking on accounts with 3 jittered retries; pessimistic lock
  for SETTLEMENT-type accounts.
- Read API (OPS/MAKER/CHECKER with object-level checks): GET
  /api/v1/accounts/{id}/balance, /statement, POST /api/v1/accounts (OPS),
  POST /api/v1/adjustments (two OPS approvals).
- Nightly balance-recompute job + ledger_balance_drift_total metric.
- Tests: property test that any generated entry balances or is rejected;
  Testcontainers integration tests for every command including duplicate
  delivery; concurrency test with 50 parallel debits on one account;
  grant test for append-only tables.

### Phase 3 — payment-api
- transfers, approvals, idempotency_keys, outbox, audit_log (hash-chained).
- POST /api/v1/transfers (MAKER): validation, idempotency (§8), maker-checker
  threshold, outbox TransferAccepted (or PENDING_APPROVAL without event).
- POST /{id}/approve|reject (CHECKER ≠ maker). Expiry job for pending approvals.
- GET /{id}, GET /?status=&from=&to= with owner scoping.
- Consumer of payments.transfer.status updating transfer.status (idempotent).
- Audit chain verification endpoint (OPS).
- Tests: idempotency matrix (same/different body, concurrent), maker-checker
  rules, owner scoping (IDOR), default-deny, Cucumber feature
  "transfer lifecycle" using REST Assured against Testcontainers + WireMock JWKS.

### Phase 4 — Orchestrator
- sagas, saga_steps, processed_replies, outbox.
- State machine exactly as ARCHITECTURE.md §5.2 including FRAUD_HOLD pause and
  resume at CAPTURE, and compensation for every step.
- Consumer of payments.transfer.events (TransferAccepted) starts a saga;
  consumer of payments.saga.replies advances it; emits TransferStatusChanged
  on payments.transfer.status and TransferCompleted/TransferFailed on
  payments.transfer.events.
- Recovery sweeper (re-issue last command after 60 s without reply).
- Metrics: saga_active, saga_step_duration_seconds{step}, outbox_pending.
- Tests: one integration test per row of README.md "Failure scenarios" that
  involves the orchestrator (credit fails after capture, redelivered command,
  crash mid-saga via restarting the consumer, ledger down then up).

### Phase 5 — Fraud screening
- rules, sanctions_list, decisions, holds, processed_commands, outbox.
- Kafka Streams topology: tumbling 60 s window count per debtor from
  payments.transfer.events; Redis sorted set for 24 h cumulative amount.
- Rule engine with the five default rules (ARCHITECTURE.md §9), evaluation by
  priority, decision persistence, replies ScreeningApproved/Held/Rejected.
- Hold queue API (CHECKER/OPS) with release/reject; release re-emits
  ScreeningApproved with releasedBy.
- Rules/sanctions admin API (ADMIN, four-eyes, audited).
- Tests: each rule in isolation; windowed velocity with TopologyTestDriver;
  hold → release → saga resumes (integration with orchestrator stubbed via
  topic assertions).

### Phase 6 — Reconciliation
- runs, breaks tables. Scheduled job + POST /api/v1/recon/runs (OPS).
- Reads ledger settlement postings via ledger read API using a service-account
  token; reads settlement CSV from infra/settlement/ or S3 (LocalStack).
- Matching per ARCHITECTURE.md §11; breaks lifecycle; report + CSV export;
  recon_breaks_total metric; Grafana alert rule.
- Tests: fixture files producing each break type; idempotent re-run of same
  date.

### Phase 7 — Observability, resilience, load
- OpenTelemetry agent wiring in start scripts; custom spans for saga steps;
  Grafana dashboards JSON (Payments overview, SAGA states, Ledger, Kafka lag).
- Resilience4j config per ARCHITECTURE.md §14; graceful shutdown; DLQ with
  OPS replay endpoint.
- load-test/ Gatling TransferSimulation (configurable users/duration), with
  an assertion that total ledger balance before == after. Write results to
  docs/benchmarks.md.
- scripts/systemd/*.service units; infra/k8s/ manifests (optional).
- Jenkinsfile: build → unit → integration → SonarQube → dependency-check →
  SBOM → package.

### Phase 8 — Hardening and docs
- Walk SECURITY.md A11 checklist; add any missing automated test.
- Fill SECURITY.md Part B with the first review's findings (even if none),
  summary table and verification log.
- Write ADRs 0001–0010. Add docs/diagrams (Mermaid is fine) and
  docs/runbooks for the four runbooks in SECURITY.md A10.
- Re-read README.md and make sure every command in it actually works.

When all phases are complete, print: the final module tree, the commands to
run everything from scratch, the test counts per module, and the Gatling
numbers from docs/benchmarks.md.
```

---

## Tips for running the prompt

- Start Claude Code in the folder with the three docs and run `/init` first
  so it indexes them, then paste the block.
- Say "Phase 1" and let it finish; review, commit, then "Phase 2", and so on.
  Phases 2–4 are the heart of the project and the parts interviewers will
  read — review those diffs line by line.
- If it tries to put all services in one database or add service-to-service
  REST calls, point it back to the "Non-negotiable rules".
- Replace the placeholder numbers in README.md (TPS, p99) with your real
  Gatling output before publishing the repo.
