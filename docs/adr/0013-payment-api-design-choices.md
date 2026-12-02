# ADR-0013: payment-api design choices (Phase 3)

Status: accepted

## Debtor-account ownership is enforced by the ledger
SECURITY.md A3 requires the debtor account to belong to the maker unless OPS submits. payment-api owns no account data
and the architecture forbids service-to-service HTTP, so it cannot check this itself. `TransferAccepted` therefore
carries `makerUserId` and `ownerCheck` (`ENFORCE`, or `SKIP` for OPS-initiated transfers, stored on the transfer).
The orchestrator forwards `ownerRef = makerUserId` in `HoldFunds` when `ownerCheck = ENFORCE`; the ledger rejects the
hold with `ACCOUNT_NOT_OWNED` if `accounts.owner_ref` differs (implemented and tested in Phase 3; the orchestrator
mapping lands in Phase 4).

## Idempotency (ARCHITECTURE section 8)
* The key is claimed with `INSERT ... ON CONFLICT DO NOTHING` in the transfer's own transaction, so a failed request
  never leaves a key behind and concurrent duplicates serialise on the unique index (one winner, the rest replay).
* The request hash is SHA-256 of the *canonical* JSON of the parsed request (sorted keys, no whitespace), so field
  order and spacing do not matter. Hashes are compared in constant time.
* Responses are stored and returned in canonical JSON, so a replay is byte-identical whether it comes from Redis or
  from Postgres (`jsonb` re-formats text; the stored body is re-canonicalised on read).
* Redis is a read-through accelerator (key `idem:{product}:{user}:{key}`, 24 h TTL). Every Redis failure degrades to
  Postgres; a Redis hit with a different hash is still `422`. Rows older than the TTL are purged hourly.
* `409 REQUEST_IN_PROGRESS` exists for a stored row with no response yet. With in-transaction claiming it can only be
  observed if a response is missing (e.g. manual intervention); it is tested by clearing the stored response.

## Maker-checker
`checker.sub != transfer.maker_user_id` is checked in the service on the token subject, before the state check, under a
row lock (`SELECT ... FOR UPDATE`), so racing checkers produce exactly one decision. The threshold test is `>=`
(README: "at or above"); ARCHITECTURE section 10 says "above" - the README wording is implemented.
An elapsed approval window blocks approval immediately; the expiry job (every 60 s) then marks the row `EXPIRED`.

## Hash-chained audit log (ADR-0009)
Each row stores `sha256(prev_hash + canonical(row))`. Appends take a transaction-scoped advisory lock so the chain is
linear under concurrency (the cost is that audited writes serialise; acceptable at this volume, and the lock is held
only for the append). `GET /api/v1/audit/verify` (OPS) walks the chain in a repeatable-read snapshot and reports the
first broken row. Every audit row is also written to the outbox for `payments.audit`.
Known limit: deleting the *tail* of the chain is detectable only by comparing against the `payments.audit` topic,
which is the independent anchor.

## Strict number parsing (all services)
Jackson was silently turning `100.5` into `100` and `"100"` into `100`. `payments-common.yml` now sets
`accept-float-as-int: false` and `allow-coercion-of-scalars: false`: amounts are JSON integers or the request is a 400.

## Other
* Persistence uses `JdbcClient` and explicit row records rather than JPA entities/MapStruct, as in the ledger; DTOs are
  records mapped by static factories. Entities are never returned from controllers.
* Orchestrator-reported statuses are restricted to `FUNDS_HELD, SCREENED, FRAUD_HOLD, CAPTURED, CREDITED, COMPLETED,
  FAILED`, never regress a terminal state, and are ignored for transfers still awaiting approval.
