# ADR-0009: Hash-chained audit log in the service's own DB plus the `payments.audit` topic

Status: accepted

## Context
Regulators and incident responders need to know who did what, and to detect after-the-fact edits to that record.

## Decision
Each audited write stores `sha256(prev_hash + canonical(row))` in an `audit_log` table in the service's own database, so any
edit or deletion breaks the chain from that point; `OPS` can verify it (`GET /api/v1/audit/verify`). The same facts are
published on `payments.audit` through the outbox for central collection. Appends take a transaction-scoped advisory lock so
the chain stays linear under concurrency.

## Status: implemented in every service (ADR-0018)
The chain began in payment-api (ADR-0013) and now lives in `common`: every service keeps its own `audit_log` and exposes
`GET /api/v1/audit/verify`. In every database the runtime role has `INSERT`/`SELECT` only on `audit_log`; the schema owner
role owns the table (ADR-0018 explains what that does and does not protect against).

## Consequences
* The chain detects tampering after the fact; it does not prevent it. Prevention is the database role without UPDATE/DELETE on
  `audit_log` (ADR-0018) and, in production, shipping the topic to storage the platform cannot write.
* The advisory lock serialises audited writes. That is acceptable at the intended volume and visible as a ceiling in the
  load test only if audit-heavy paths dominate.
