# Security

This document has two halves. **Part A** is the security design the platform
must satisfy — it is written before the code and reviewed against the code.
**Part B** is the living findings register, kept in the same format as the
UAM repository's `SECURITY.md`, so that every reviewer sees what was found,
what was fixed, how it was verified and what is still open.

Reporting a vulnerability: open a private security advisory on the GitHub
repository or email the maintainer. Do not open a public issue.

---

## Part A — Security design

### A1. Assets and threat model

| Asset | Threat | Primary control |
|---|---|---|
| Customer funds (ledger balances) | Unauthorized or duplicated money movement | Double-entry invariants, idempotency, SAGA compensation, append-only journal, maker-checker |
| Access tokens | Theft, replay, forgery | RS256 via UAM JWKS, short expiry (≤ 15 min), `iss`/`aud`/`product` validation, no tokens in logs or URLs |
| Account and transfer data | Disclosure, tampering | RBAC per endpoint, object-level authorization, masked logging, TLS, hash-chained audit |
| Kafka topics | Injection of forged commands | Network isolation, SASL/SCRAM + ACLs in prod, schema validation, `producer` claim checked against topic ACL |
| Databases | Direct manipulation | Per-service roles with least privilege, no `UPDATE/DELETE` on journal tables, secrets outside the repo |
| Fraud rules / sanctions list | Silent weakening | `ADMIN` only, four-eyes on changes, audited, versioned |
| Settlement files | Tampered or replayed files | Checksum manifest, one file per date, immutable storage |
| The platform itself | DoS, poison messages, dependency CVEs | Rate limits at Kong, bulkheads, DLQ, OWASP dependency-check + SBOM in CI |

Out of scope: physical security, UAM's own internals (covered by UAM's
`SECURITY.md`), scheme/network connectivity.

### A2. Authentication

- Every service is an OAuth2 resource server. Tokens are validated locally
  against UAM's JWKS (cached, refreshed on unknown `kid`); no introspection
  call per request.
- Required claims: `iss` = configured issuer, `exp`, `sub`, `product` =
  `payments`, `roles`. Tokens missing any of these are rejected with `401`.
- Clock skew tolerance 30 s. Tokens are accepted only in the `Authorization`
  header — never as a query parameter or cookie.
- No anonymous endpoints except `/actuator/health` (liveness only, no details)
  and Swagger in the `dev` profile.
- Service accounts (reconciliation → ledger read API) are real UAM accounts
  with the minimum role, rotated like any credential.

### A3. Authorization

| Capability | Role(s) | Extra rule |
|---|---|---|
| Submit transfer | `MAKER` | debtor account must belong to the maker's `owner_ref` unless `OPS` |
| Approve / reject transfer | `CHECKER` | `checker ≠ maker`, enforced in service layer |
| Read transfer / statement | `MAKER`, `CHECKER`, `OPS` | makers see only their own accounts |
| Release / reject fraud hold | `CHECKER`, `OPS` | releaser ≠ maker |
| Manual ledger adjustment | `OPS` | two distinct `OPS` approvals |
| Edit fraud rules, sanctions list | `ADMIN` | four-eyes, audited |
| Replay DLQ, run reconciliation, resolve breaks | `OPS` | audited |
| Actuator beyond health | `ADMIN` | separate management port in prod |

- Method-level `@PreAuthorize` on every controller method plus an object-level
  check in the service (prevents IDOR — UAM finding SEC-07 is the lesson).
- Default-deny: `SecurityFilterChain` ends with `.anyRequest().authenticated()`
  and a test asserts that no endpoint is reachable without a token.
- Authorization decisions are logged (`decision`, `role`, `resource`) at INFO
  without payloads.

### A4. Input validation and API hygiene

- Bean Validation on every DTO; amounts `> 0`, currency ISO 4217 whitelist,
  account IDs pattern `^ACC-\d{4,12}$`, `remittanceInfo ≤ 140` chars.
- Reject unknown JSON properties (`FAIL_ON_UNKNOWN_PROPERTIES=true`).
- Request body limit 64 KB; settlement file upload limit 50 MB with content
  sniffing (CSV only).
- RFC 9457 error responses never include stack traces or SQL.
- CORS: no wildcard; allowed origins are an explicit list per profile, and
  `allowCredentials` is false for the API (tokens are bearer, not cookies).
- Security headers at Kong and Spring: `HSTS`, `X-Content-Type-Options`,
  `Cache-Control: no-store` on all API responses.
- Client IP is taken from Kong's trusted `X-Real-IP` only when the request
  arrived from Kong's address; any other `X-Forwarded-For` is ignored.

### A5. Financial integrity controls

- `Idempotency-Key` mandatory on transfer creation; hash of canonical body
  stored; mismatch → `422`.
- Journal tables: application DB role has `INSERT`/`SELECT` only. Verified by
  a migration test that attempts `UPDATE` and expects failure.
- Every ledger command is processed at most once (`processed_commands`,
  `UNIQUE(command_id)` on `journal_entries`).
- Compensation paths are tested for every step; a transfer cannot end in a
  terminal state with an `ACTIVE` hold (checked by the nightly invariant job).
- Nightly job recomputes balances from postings and alerts on drift.
- Maker-checker and fraud-hold release require a different human than the
  initiator; the check is on `sub`, not on display name.
- Amount thresholds and fraud rules are configuration, versioned, and changes
  are audited with before/after values.

### A6. Secrets and configuration

- Nothing secret in the repository. `.env.example` lists names only.
- Dev: `.env` (git-ignored). Prod: environment variables injected by `systemd`
  `EnvironmentFile` with mode `0600`, or Infisical/AWS Secrets Manager as in
  UAM.
- Kafka in prod uses SASL/SCRAM over TLS; each service has its own principal
  with ACLs restricted to the topics in `ARCHITECTURE.md §7.1`.
- Database: one role per service, `CONNECTION LIMIT`, no superuser, TLS
  (`sslmode=require`) in prod.
- Startup fails fast if a required secret is missing (no silent defaults).

### A7. Logging, audit and privacy

- Logs never contain tokens, full account numbers (last 4 only), request
  bodies, or anything under a key matching `(?i)secret|password|token|key`.
  The shared redaction filter has a unit test with adversarial samples.
- Audit log per service: `who (sub)`, `what`, `on (resource id)`, `when`,
  `from (ip, correlationId)`, `before/after` for configuration changes;
  hash-chained; `OPS` can verify the chain; retention 7 years in prod.
- Data minimization: the platform stores account references, not customer
  PII; names appear only in the sanctions screening input and are not
  persisted beyond the decision record.
- Debug-level request logging is compile-time disabled in `prod` (UAM
  finding SEC-18).

### A8. Transport and network

- TLS 1.2+ at Kong; internal traffic on a private network. For single-VM
  deployment the internal services bind to `127.0.0.1` only.
- Management endpoints on a separate port (`management.server.port`) not
  exposed by Kong.
- Kafka and Postgres ports are never published outside the host in prod
  compose files.

### A9. Supply chain and build

- OWASP dependency-check fails the build on CVSS ≥ 7.
- CycloneDX SBOM generated on every build and attached to releases.
- Checkstyle, PMD, SpotBugs (with `find-sec-bugs`) in `verify`.
- Dependabot/Renovate enabled; base images pinned by digest.
- Maven enforcer: no `SNAPSHOT` dependencies on `main`, Java 21 required.

### A10. Operational security

- Graceful shutdown; no in-flight money movement is lost on `SIGTERM`.
- DLQ replay is an `OPS` action, audited, and re-validates the schema.
- Rate limits: Kong per-user (60 req/min on `POST /transfers`), per-IP, plus
  Resilience4j bulkheads in the service.
- Runbook in `docs/runbooks/` for: suspected duplicate payment, stuck saga,
  balance drift alert, DLQ growth, compromised token.

### A11. Security test checklist (must pass before a release)

Status as of the first review (2026-11-13). `[x]` means an automated test exists and passed in `./mvnw verify`.

- [x] No endpoint reachable without a valid token (automated) - `EndpointSecurityIT` in payment-api, ledger-service,
  orchestrator, fraud-screening and reconciliation enumerate every mapped route and expect 401
- [x] Maker cannot approve own transfer (automated) - `ApprovalIT.theMakerCanNeverApproveOrRejectTheirOwnTransferEvenWithTheCheckerRole`
- [x] Maker cannot read another owner's statement (automated) - `AccountApiIT.aMakerCannotReadSomeoneElsesBalanceOrStatementAndLearnsNothingAboutExistence`,
  `TransferQueryIT.aMakerCannotReadAnotherMakersTransferAndCannotTellItExists`
- [x] Same idempotency key + different body -> `422` (automated) - `IdempotencyIT.sameKeyWithADifferentBodyIsRejectedWith422AndChangesNothing`
- [x] Replayed Kafka command does not double-post (automated) - `LedgerCommandsIT.redeliveredCommandsDoNotDoublePostAndTheStoredReplyIsResent`,
  `SagaIdempotencyIT`, `LedgerKafkaFlowIT`
- [x] `UPDATE`/`DELETE` on `postings` denied for app role (automated) - `JournalGrantsIT.postingsAreAppendOnly` / `journalEntriesAreAppendOnly`
- [x] Token in query string is ignored (automated) - `ApplicationIT.tokenInQueryStringIsIgnored` (payment-api) and
  `EndpointSecurityIT.aTokenInTheQueryStringIsNotAnAuthenticationMethod` (ledger-service, orchestrator)
- [x] Redaction filter masks all adversarial samples (automated) - `RedactorTest`
- [x] CORS does not echo arbitrary origins (automated) - `EndpointSecurityIT.corsNeverEchoesAnArbitraryOrigin`
- [ ] Dependency-check clean at CVSS >= 7 (CI) - wired (`-Psecurity`, Jenkinsfile stage) but **not run** in the first review
  (see SEC-13)
- [ ] Manual: review Kong config, Kafka ACLs, DB grants on the target host - **not done**: there is no target host yet

Also covered by tests added in the first review: request bodies over 64 KB are refused (`RequestSizeLimitFilterTest`,
`EndpointSecurityIT`), `X-Forwarded-For`/spoofed `X-Real-IP` never reach the audit log (`ClientIpTest`, `EndpointSecurityIT`),
HSTS on HTTPS and `no-store` on every response (`SecurityHeadersIT`), DLQ replay is OPS-only, whitelisted and re-validated
(`DlqReplayIT`), management endpoints are unreachable on the public port (`ManagementPortIT`).

---

## Part B — Findings register

Format and process mirror the UAM repository. Each finding gets an ID
(`SEC-nn`), severity (Critical / High / Medium / Low), status
(Open / Fixed / Accepted / Unresolved), the commit that fixed it and the
verification performed.

### B1. Scope and method

- Code review of all five services, migrations, compose, systemd, Kubernetes and Jenkins files (Kong is not in this
  repository and was not reviewed).
- Automated: SpotBugs + find-sec-bugs, Checkstyle, PMD, ArchUnit rules, the security integration tests in A11, all
  green in `./mvnw verify`. OWASP dependency-check was **not** run (SEC-13).
- Dynamic: authenticated API runs with each role against a live local platform (Phase 7 load test and the manual
  walk-through); unauthenticated probes of every route are automated (`EndpointSecurityIT`). Kafka message injection was
  done through the DLQ replay and the Kafka flow tests, not by an adversary with broker access.
- Reviewed by: the author with an AI pair (Claude), 2026-11-13. This is a self-review: it finds what the author and the
  tests think of, and it is not a substitute for the independent review in B7.

### B2. Summary

| Severity | Open | Fixed | Accepted |
|---|---|---|---|
| Critical | 0 | 0 | 0 |
| High | 0 | 1 | 0 |
| Medium | 1 | 3 | 0 |
| Low | 2 | 6 | 3 |

(`Unresolved` items are counted under Open.) Everything marked Fixed was found before any release or deployment.

### B3. Findings

Use this template for every entry:

```
### SEC-nn — <title>
Severity: <Critical|High|Medium|Low>   Status: <Open|Fixed|Accepted|Unresolved>
Affected: <service / file / endpoint>
Description: what the issue is and how it could be exploited.
Impact: what an attacker gains.
Fix: what was changed (commit <sha>).
Verification: how it was confirmed fixed (test name, manual steps).
```

#### Findings from the first review

### SEC-01 - Actuator endpoints anonymous on the public port
Severity: High   Status: Fixed
Affected: common `PaymentsSecurityAutoConfiguration.actuatorSecurityFilterChain` (introduced and fixed during Phase 7)
Description: the matcher that decides "this request arrived on the loopback management port" compared two boxed `Integer`
values with `!=`. Above 127 that is a reference comparison, so it was always true and every actuator endpoint
(`/actuator/prometheus`, `/metrics`, ...) became anonymous on the **public** port.
Impact: unauthenticated disclosure of metrics and internals to anyone who can reach the API.
Fix: numeric comparison via `intValue()`; the public port serves no `/actuator` at all once a management port is set.
Verification: `ManagementPortIT` (metrics reachable on the management port, nothing sensitive exposed, public port serves
no actuator) and `EndpointSecurityIT.withoutASeparateManagementPortActuatorBeyondHealthIsAdminOnly` (MAKER/OPS/CHECKER 403,
ADMIN 200, anonymous 401). Found by those tests before any build was released.

### SEC-02 - No request body size limit
Severity: Medium   Status: Fixed
Affected: all services (SECURITY A4 requires 64 KB)
Description: nothing bounded request bodies beyond the container default, so a large JSON body would be buffered and parsed
before validation.
Impact: memory / CPU exhaustion by a caller sending large bodies.
Fix: `RequestSizeLimitFilter` in `common`, ahead of Spring Security: a declared `Content-Length` over
`payments.http.max-body-bytes` (default 65 536) is answered 413 `PAYLOAD_TOO_LARGE` unread; bodies of unknown length are
counted while read.
Verification: `RequestSizeLimitFilterTest` (3 cases), `EndpointSecurityIT.aBodyOverSixtyFourKilobytesIsRefusedWith413AndNothingIsCreated`.

### SEC-03 - Audit log recorded the socket address and could not use the trusted proxy
Severity: Low   Status: Fixed
Affected: payment-api `AuditService` (SECURITY A4, UAM SEC-15)
Description: `X-Forwarded-For` was (correctly) ignored, but behind Kong every audit row would carry Kong's address because
`X-Real-IP` was not honoured even from the trusted proxy.
Impact: audit rows cannot attribute actions to a client address; the obvious fix (trusting the header) would allow spoofing.
Fix: `ClientIp.resolve`: `X-Real-IP` is used only when the TCP peer is listed in `payments.security.trusted-proxies` (empty by
default) and the value is a plain IP literal; `X-Forwarded-For` is never used.
Verification: `ClientIpTest` (4 cases incl. spoofing from an untrusted peer and log-injection values),
`EndpointSecurityIT.forwardedHeadersFromAnUntrustedPeerNeverReachTheAuditLog`. Deployment action: set `trusted-proxies` (B6).

### SEC-04 - HSTS header not emitted by the services
Severity: Low   Status: Fixed
Affected: all services (SECURITY A4: "HSTS at Kong and Spring")
Description: only `Cache-Control` and `X-Content-Type-Options` were configured.
Impact: none while Kong adds HSTS; a gap if a service is ever reached over TLS directly.
Fix: `Strict-Transport-Security: max-age=31536000; includeSubDomains` (Spring emits it on HTTPS requests only).
Verification: `SecurityHeadersIT.httpsResponsesCarryHstsAndEveryResponseIsNoStoreAndNoSniff`.

### SEC-05 - Missing negative tests for CORS and for anonymous access in two services
Severity: Low   Status: Fixed
Affected: tests (A11 items 1 and 9)
Description: CORS was safe by configuration (no allowed origins) but untested; ledger-service and orchestrator had no
route-enumerating anonymous-access test, so a future controller could have shipped unauthenticated unnoticed.
Fix / Verification: `EndpointSecurityIT.corsNeverEchoesAnArbitraryOrigin`; `EndpointSecurityIT` added to ledger-service and
orchestrator (it also asserts every controller method carries `@PreAuthorize`).

### SEC-06 - Container health checks and bind addresses did not match the hardened runtime
Severity: Low   Status: Fixed
Affected: all five Dockerfiles, `application-prod.yml`
Description: after the management-port change each `HEALTHCHECK` still probed the public port (which now serves no
actuator), containers bound loopback only, and a hard-coded loopback management address would have made Kubernetes probes fail.
Impact: availability only, but it pushes operators to "fix" it by re-exposing actuator.
Fix: health checks use the management port inside the container; `BIND_ADDRESS=0.0.0.0` in images; `MANAGEMENT_ADDRESS` is
configurable and `infra/k8s` pairs `0.0.0.0` with a NetworkPolicy (management ports reachable from `monitoring` only).
Verification: manifests render (`kubectl kustomize`); not run on a cluster. Images were not built in this review.

### SEC-07 - Per-role connection limit versus pool sizes
Severity: Low   Status: Accepted
Affected: test infrastructure, and a sizing rule for production
Description: each cached Spring test context held a default-size pool against roles with `CONNECTION LIMIT 30`; adding test
classes made later contexts fail to start (now capped at 4-6). Recorded because the production limit (30 per role) and
`maximum-pool-size` (10-20) must be sized together across replicas.

### SEC-08 - Hash-chained audit exists only in payment-api; `audit_log` is not append-only at the database
Severity: Medium   Status: Fixed
Affected: orchestrator, ledger-service, fraud-screening, reconciliation; payment-api `audit_log` grants
Description: SECURITY A7 asks for a hash-chained audit log per service; only payment-api had one, and the application role of
payments_db could `UPDATE`/`DELETE` it (the chain detects edits but does not prevent them).
Impact: an attacker with the application's DB connection could alter payment-api audit rows (detectable) and left no
tamper-evident trail in the other services.
Fix: the chain moved to `common` (same hash format; the existing 60 861-row payment-api chain still verifies) and every service
keeps its own `audit_log` with `GET /api/v1/audit/verify` (OPS). Recorded: account creation and adjustments (ledger), fraud
rule / sanctions changes with before/after and hold decisions, reconciliation runs, changed-file overrides and break decisions,
DLQ replays (all services). The four databases that still ran the application as schema owner got owner/runtime role splits
(ADR-0012 pattern, ADR-0018); the runtime role has `INSERT`/`SELECT` only on `audit_log` and cannot alter or truncate anything.
Verification: `AuditChainIT` (payment-api incl. `theRuntimeRoleCannotRewriteDeleteOrTruncateTheAuditLog`, ledger-service,
orchestrator), `HoldQueueIT`, `AdminIT`, `ReconApiIT` (actions chained, chain verifies, `permission denied` for UPDATE / DELETE /
TRUNCATE as the runtime role); live: all five `audit/verify` valid, `UPDATE audit_log` as `ledger_svc` refused.
Existing databases need `infra/postgres/upgrade-to-owner-roles.sql` once.

### SEC-09 - No JSON-schema event contracts
Severity: Low   Status: Open
Affected: ARCHITECTURE section 7.3 (`common/src/main/resources/schemas`, "validated in contract tests")
Description: schemas and schema contract tests were specified but do not exist. Consumers parse the envelope strictly, DLQ
replay re-validates it and each command/reply pair is exercised end to end, but a payload field rename in one service would be
caught only by those integration flows.
Suggested fix: one JSON schema per event type, validated in the producer's and the consumer's tests.

### SEC-10 - Kafka authentication and encryption are not configured
Severity: Medium (for production)   Status: Fixed (with a stated limit: SEC-16)
Affected: all services' Kafka configuration (SECURITY A1/A6; B4)
Description: no SASL/SCRAM or TLS properties existed in the prod profiles and the `producer` claim was not checked against the
topic's writers.
Impact: anyone who can reach the broker could inject forged commands (for example `CaptureHold`).
Fix: `payments-kafka-secure.yml` (SASL/SCRAM-SHA-512, `SASL_SSL` by default) imported by the prod profile of the four services
that use Kafka; `KafkaSecurityGuard` fails startup if credentials, bootstrap servers or a non-plaintext protocol are missing
(an unresolved placeholder would otherwise only show up later as failed authentication); the default-deny ACL policy
`infra/kafka/acls.csv` with `infra/kafka/secure-setup.sh`; consumer-side `ProducerPolicy` in all five listeners.
Verification: `KafkaSecurityIT` on a real SCRAM + StandardAuthorizer broker applies the shipped CSV and tries every service
principal against every topic with real producers and consumers (7 cases: full matrix, named forgeries refused, group ACLs,
Kafka Streams prefix ACLs, wrong password / unknown user, fail-fast config); `ProducerPolicyTest`. Live: the four services ran
as their own principals against a broker provisioned by `secure-setup.sh` and processed saga traffic with no authorisation or
authentication errors in any service log.
Not exercised: TLS (SASL_PLAINTEXT stood in) and the broker's own listeners.

### SEC-11 - Token revocation is bounded by token lifetime
Severity: Low   Status: Accepted
Affected: all services (design, SECURITY A2)
Description: tokens are validated locally against the JWKS; there is no introspection or deny-list, so a revoked token works
until it expires (<= 15 min). Mitigation: short lifetime and the compromised-token runbook (key rotation, service restart).

### SEC-12 - Reconciliation's UAM login contract is untested against real UAM
Severity: Low   Status: Fixed (contract tested on both sides; not run end to end)
Affected: reconciliation `UamLoginTokenProvider`; UAM
Description: reconciliation called `POST /auth-service/api/v1/auth/login` with a username, which does not exist in UAM: UAM's login is
`/v1/auth/login` with email, password and a CAPTCHA (and MFA for privileged roles), which a batch job cannot do. UAM tokens also lacked
the `product` claim every payments service requires, and UAM had no `payments` product or roles.
Fix (ADR-0020): UAM gained service accounts with a machine-to-machine `POST /v1/auth/service-token` (no CAPTCHA, MFA or session;
tokens refused by UAM itself), the `product` claim, and the `payments` product with privileged roles; reconciliation's default URL
points at the new endpoint.
Verification: UAM `JwtServicePaymentsContractTest` (UAM tokens validated with Nimbus against UAM's JWKS and the payments claim rules)
and `ServiceAccountIntegrationTest` (4 cases); reconciliation `LedgerClientTest` and `ReconRunIT` against the new path.

### SEC-13 - Dependency vulnerability scan not run
Severity: Medium   Status: Unresolved
Affected: all modules (SECURITY A9, UAM SEC-17)
Description: OWASP dependency-check is configured (`-Psecurity`, fails at CVSS >= 7) and is a Jenkins stage, but it needs an
NVD API key to download the feed in reasonable time and was not run in this review. The CycloneDX SBOM is generated by every `verify`.
Action: run the Jenkins stage (or `./mvnw -Psecurity verify -DnvdApiKey=...`) and record the result here before release.

### SEC-14 - Management port is unauthenticated by design
Severity: Low   Status: Accepted
Affected: all services
Description: metrics and health on the management port need no token; the control is the network (loopback bind, or a
NetworkPolicy in Kubernetes). With `MANAGEMENT_ADDRESS=0.0.0.0` and no firewall the metrics are exposed (no secrets or customer
data, but volumes and internal names).

### SEC-15 - The service process holds the schema-owner credentials
Severity: Low   Status: Fixed
Affected: all services (ADR-0012, ADR-0018)
Description: Flyway ran inside each application at startup as the owner role, so `DB_MIGRATION_USER/PASSWORD` sat in the same
environment as the runtime credentials, and anyone who could read the service's environment could bypass the owner/runtime
split.
Fix (ADR-0019): production services run with Flyway disabled and refuse to start on a pending or failed schema
(`SchemaVersionGuard`, reading the history as the runtime role); the same jar in the `migrate` profile is a one-shot process that
migrates as the owner and exits (`payments-migrate@.service` as its own user with a root-only env file; Kubernetes Jobs with their own
secret; Jenkins migrates before each restart and stops on failure).
Verification: `SchemaMigrationIT` (4 cases); `check-units.sh`; each real jar run in `prod,migrate` against the development databases
with only `DB_URL` and the owner credentials in its environment: exit 0, only Flyway started.
Not exercised: the units on a real systemd host and the Jobs on a cluster.

### SEC-16 - Kafka TLS and the broker's own listeners were not exercised
Severity: Low   Status: Open
Affected: deployment (SECURITY B6)
Description: the client side is configured for `SASL_SSL` and proven for SASL/SCRAM + ACLs, but TLS itself (certificates, a private
CA via `JAVA_TOOL_OPTIONS`, hostname verification) was not tested, and the test broker's internal listener is plaintext with an
anonymous super user, which production must not copy. SCRAM credential rotation is just re-running `secure-setup.sh`.
Action: bring up the production broker with TLS on every listener and run `KafkaSecurityIT`'s checks against it.

#### Pre-registered items to verify during the first review

These are the classes of issue found in UAM, listed here so the first review
of this codebase explicitly checks each one:

- Admin / ops endpoints with authorization accidentally disabled (UAM SEC-01)
- Any internal utility controller exposed without auth (UAM SEC-02)
- Cross-tenant or cross-user access via guessable IDs (UAM SEC-07)
- Secrets or request bodies in logs (UAM SEC-04, SEC-18)
- Wildcard CORS with credentials (UAM SEC-09)
- Trusting `X-Forwarded-For` (UAM SEC-15)
- Enumeration via differing error responses (UAM SEC-16)
- Vulnerable dependencies (UAM SEC-17)


Result of checking each class in the first review:

| Class (UAM ref) | Result | Evidence |
|---|---|---|
| Admin / ops endpoints with authorization disabled (SEC-01) | One real instance found in development (SEC-01 above), fixed; none remain | `EndpointSecurityIT` x5 services, `@PreAuthorize` on every controller method asserted in payment-api, ledger-service, orchestrator |
| Internal utility controller exposed without auth (SEC-02) | None. The only test-only endpoint (`SlowEndpoint`) lives in test sources and is imported by one test | `grep` of main sources; endpoint enumeration tests |
| Cross-tenant / cross-user access via guessable IDs (SEC-07) | None found; foreign and missing resources both answer 404 | `TransferQueryIT`, `AccountApiIT` |
| Secrets or request bodies in logs (SEC-04, SEC-18) | None found; no request-logging filter, prod log level INFO, tokens/keys/passwords/account numbers masked | `RedactorTest`, config review |
| Wildcard CORS with credentials (SEC-09) | None; no origins allowed | `EndpointSecurityIT.corsNeverEchoesAnArbitraryOrigin` |
| Trusting `X-Forwarded-For` (SEC-15) | Not trusted; `X-Real-IP` only from configured proxies (SEC-03 above) | `ClientIpTest` |
| Enumeration via differing error responses (SEC-16) | None found for resources; one Problem Details shape for all errors, no stack traces | `AccountApiIT`, `TransferQueryIT` |
| Vulnerable dependencies (SEC-17) | **Not checked** (SEC-13 above) | - |

### B4. Suspected issues and hardening notes

Items that are not confirmed vulnerabilities but should be revisited:

- Kafka without SASL in the dev compose — acceptable for dev, must not be
  copied to prod. Production uses `payments-kafka-secure.yml` and `infra/kafka/secure-setup.sh` (SEC-10).
- Single-node Kafka (KRaft) has no replication; `acks=all` is meaningful only
  with `min.insync.replicas ≥ 2` in prod.
- The polling outbox relay has a small window for duplicate publication;
  consumers de-dup. (The `outbox_duplicate_publish_total` metric named here was never implemented; `outbox_pending` and
  `outbox_lag_seconds` exist.)
- The in-flight settlement account is one row every transfer locks: a throughput limit, not a safety issue (ADR-0007, docs/benchmarks.md).
- API admission control: at 200 concurrent users the bulkheads shed load but the accepted work built a saga backlog that drained
  slowly (docs/benchmarks.md). Capacity planning must use `saga_active`, not request rate.
- There is no API to freeze an account (status `FROZEN` is honoured but set in the database); the balance-drift runbook notes it.

### B5. Verification log

| Date | Finding | Method | Result | By |
|---|---|---|---|---|
| 2026-11-13 | SEC-01 | `ManagementPortIT`, `EndpointSecurityIT` | pass | author + Claude |
| 2026-11-13 | SEC-02 | `RequestSizeLimitFilterTest`, `EndpointSecurityIT` (70 KB body -> 413, nothing created) | pass | author + Claude |
| 2026-11-13 | SEC-03 | `ClientIpTest`, `EndpointSecurityIT` | pass | author + Claude |
| 2026-11-13 | SEC-04 | `SecurityHeadersIT` | pass | author + Claude |
| 2026-11-13 | SEC-05 | new `EndpointSecurityIT` in ledger-service and orchestrator; CORS test in payment-api | pass | author + Claude |
| 2026-11-13 | SEC-08 | audit-chain ITs in 5 services; live `audit/verify` x5; runtime role `UPDATE audit_log` refused | pass | author + Claude |
| 2026-11-13 | SEC-10 | `KafkaSecurityIT` (real SCRAM + ACL broker); live run of 4 services as separate principals | pass (TLS not exercised) | author + Claude |
| 2026-11-17 | SEC-12 | UAM `JwtServicePaymentsContractTest`, `ServiceAccountIntegrationTest`; reconciliation tests on the new path | pass (not run end to end) | author + Claude |
| 2026-11-17 | SEC-15 | `SchemaMigrationIT`; `check-units.sh`; real jars in `prod,migrate` against dev DBs (exit 0, Flyway only) | pass (units/Jobs not run on a host/cluster) | author + Claude |
| 2026-11-13 | SEC-06 | `kubectl kustomize infra/k8s` renders 15 objects; Dockerfiles reviewed, images not built | partial | author + Claude |
| 2026-11-13 | Load / invariants | 25, 50, 100 concurrent users: ledger customer money, in-flight, holds and drift unchanged (docs/benchmarks.md) | pass; 200 users saturates (not settled when checked) | author + Claude |
| 2026-11-13 | Graceful shutdown | SIGTERM orchestrator mid-backlog: clean exit in 3 s, sagas resumed, DR = CR, no drift, no duplicate command ids | pass | author + Claude |

### B6. Required manual actions on deployment

1. Create Kafka principals and ACLs per service with `infra/kafka/secure-setup.sh` (policy: `infra/kafka/acls.csv`); enable
   TLS on every listener and put the broker CA in each JVM's trust store (SEC-16).
2. Create the five Postgres runtime roles and five schema-owner roles as in `infra/postgres/init.sql` (an existing volume:
   `infra/postgres/upgrade-to-owner-roles.sql`); confirm `postings`, `journal_entries` and every `audit_log` have
   no `UPDATE`/`DELETE` for application roles.
3. Configure Kong: TLS certificate, rate limiting, strip `X-Forwarded-*`,
   route only `/api/v1/transfers/**` and `/api/v1/accounts/**` read paths.
4. Apply UAM migration V6 (`payments` product, `MAKER`/`CHECKER`/`OPS` roles) with UAM's Flyway plugin; create the reconciliation
   service account (`POST /v1/admin/service-accounts`, role `OPS`); set `PAYMENTS_ISSUER` to UAM's `auth.jwt.issuer` everywhere.
5. Set `management.server.port` and firewall it.
6. Enable log shipping with the redaction filter active.
7. Set `payments.security.trusted-proxies` to Kong's address(es) so audit rows carry the client's address (SEC-03).
8. Run the dependency-check stage and fill in SEC-13 before the first release.
9. Run each service's migration (`payments-migrate@<svc>` / the Kubernetes Job) before starting it; keep `/etc/payments/<svc>.migrate.env`
   root-only (SEC-15).
10. Before handling real money: complete SEC-16 (Kafka TLS).

### B7. Tools and checks not yet available

- Penetration test by an independent party.
- Static analysis beyond SpotBugs (e.g. Semgrep ruleset for Spring).
- Chaos testing of Kafka broker loss under load.
