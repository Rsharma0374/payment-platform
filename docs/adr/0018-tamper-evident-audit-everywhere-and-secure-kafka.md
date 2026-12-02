# ADR-0018: Audit chain in every service, owner/runtime database roles, and authenticated Kafka (SEC-08, SEC-10)

Status: accepted (completes ADR-0009; extends ADR-0012 to the other four databases)

## Context
The first security review (SECURITY.md Part B) left two Medium findings open. SEC-08: only payment-api kept a hash-chained
audit log, and even there the runtime database role could `UPDATE`/`DELETE` it. SEC-10: Kafka had no authentication or
encryption configured and nothing checked the `producer` claim of a message against the topic's writers.

## SEC-08: one audit component, in every service, append-only for the runtime role

**One implementation.** `AuditService`, `AuditVerifier`, `CanonicalJson` and `GET /api/v1/audit/verify` moved from payment-api
to `common` (`AuditAutoConfiguration`). The hash format is unchanged: the 60 861-row chain that payment-api had written
during development still verifies with the relocated code. Each service owns its `audit_log` table in its own database (a
migration per service), so there is no cross-service coupling; the chain is per service, serialised by a transaction-level
advisory lock as before. reconciliation has no outbox, so its chain is kept without publishing to `payments.audit`.

**What is recorded** (actor = token `sub`, with before/after where state changes): ledger - account creation and adjustment
requested / approved / rejected; fraud-screening - rule and sanctions changes proposed / applied / rejected (before and
after, SECURITY A5), hold released / rejected; reconciliation - run requested, changed-settlement-file override, break
investigating / resolved; every service - DLQ replay. Automated processing (sagas, commands, screening decisions) is not
audited here; it is already recorded by its own tables, outbox and the ledger journal.

**Database roles.** The ledger already ran Flyway as a schema owner and the application as a restricted role (ADR-0012).
The other four databases now do the same (`payments_owner`, `saga_owner`, `fraud_owner`, `recon_owner`). A migration in each
grants the runtime role `SELECT, INSERT, UPDATE, DELETE` on the service's tables (now and, through default privileges, for
tables later migrations create) and then `REVOKE`s `UPDATE, DELETE, TRUNCATE` on `audit_log`. The runtime role no longer
owns anything, so it also cannot `ALTER`, `DROP`, `TRUNCATE` or `GRANT`; that is a strict reduction from before, when it was
the owner. A future append-only table must `REVOKE` explicitly (default privileges grant DML).
`infra/postgres/upgrade-to-owner-roles.sql` upgrades a volume created before this change (init scripts run only once); it was
applied to the development database.

**What this does and does not protect against.** It stops a compromised or buggy *runtime connection* (SQL injection, a code
path that edits audit rows) from rewriting the audit trail, and the chain still detects edits made some other way. It does
**not** stop someone who holds the owner credentials, and today the service process holds them, because Flyway runs inside
the application at startup (`DB_MIGRATION_*` sit in the same environment file as the runtime password). That was SEC-15, since closed
by ADR-0019: production migrations run in a separate one-shot process and the service never holds the owner credentials.

## SEC-10: authenticated, authorised Kafka

**Authentication.** `payments-kafka-secure.yml` (imported by the prod profile of payment-api, orchestrator, ledger-service and
fraud-screening) configures SASL/SCRAM-SHA-512 over TLS (`SASL_SSL` default) with one principal per service. Reconciliation
does not use Kafka and has none. Spring leaves an unresolvable `${KAFKA_PASSWORD}` as literal text, so a missing secret
would not have failed startup; `KafkaSecurityGuard` now refuses to start if the bootstrap servers, credentials or protocol are
missing or `PLAINTEXT`.

**Authorisation.** `infra/kafka/acls.csv` is the policy, one row per grant, default-deny (`allow.everyone.if.no.acl.found=false`).
`infra/kafka/secure-setup.sh` creates the SCRAM users and applies it. The same file drives `KafkaSecurityIT`, which applies it
to a real SCRAM + StandardAuthorizer broker and tries every principal against every topic with a real producer and consumer,
so the policy that is tested is the policy that ships. Each service also gets `WRITE` on the topics it consumes (and their
`.dlq`), because OPS DLQ replay republishes there with the service's own principal. That lets a compromised service inject
into its *own* input topic; it can already act as that service, and the consumer-side check below keeps the original
claim on replayed messages.

**Producer claim.** `ProducerPolicy` (called by all five listeners) refuses a message whose envelope `producer` may not write
that topic, and `TransferAccepted` from anyone but payment-api, as a non-retryable failure (it goes to the DLQ). It is a second
layer: the claim is text in the message, so the broker ACLs are the control that matters.

## Verified
In tests: the audit chain and its append-only grants in every service (`AuditChainIT` x3, `HoldQueueIT`, `ReconApiIT`,
`AdminIT`), the SASL/SCRAM/ACL matrix on a real broker (`KafkaSecurityIT`, 7 cases including wrong password, group ACLs,
Kafka Streams prefix ACLs and the fail-fast guard), `ProducerPolicyTest`. Live: the four Kafka services ran as their own
principals against a secured broker provisioned by `secure-setup.sh` and processed saga traffic (about 100 sagas completed
in 30 s while a backlog re-drove through it, including the fraud Kafka Streams application) with no authorisation or
authentication error in any service log; `audit/verify` was valid in all five services and the DLQ API read a `.dlq` topic as
the service principal.

## Not covered
TLS (the integration test and live run use `SASL_PLAINTEXT`; the only difference is the protocol, but it was not exercised);
the broker's own listeners (the test broker uses a plaintext internal listener with an anonymous super user, which production
must not); ACLs for operational tooling (topic creation, monitoring); SCRAM credential rotation beyond re-running the script.
