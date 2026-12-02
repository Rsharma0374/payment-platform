# ADR-0015: fraud-screening design choices (Phase 5)

Status: accepted

## Rules are data; evaluation is a pure engine
The five rules of ARCHITECTURE section 9 are rows in `fraud_db.rules` (type, params, action, enabled, priority) seeded by
migration V2, and one small `RuleEvaluator` per type. `RuleEngine` reads the rows on every screening (always fresh, no
cache to invalidate), evaluates every enabled rule in priority order and decides: any REJECT wins, else any HOLD, else
APPROVE. All rules are evaluated, so the decision record lists everything that fired, not only the deciding rule.
`SINGLE_AMOUNT` (INR 10,00,000) is ranked ahead of the velocity rules because any such transfer also exceeds the
INR 5,00,000 24 h limit; the most specific cause is reported first.

## Sanctions: exact on account references, Jaro-Winkler on names
The spec says "creditor name/account fuzzy-matches (Jaro-Winkler >= 0.92)". Account ids are short and share a prefix:
`ACC-1001` vs `ACC-1002` scores 0.95, so fuzzy-matching them would flag neighbouring innocent accounts (a test pins this).
Account references are therefore compared exactly (case/space-insensitive); a creditor *name*, when the command carries
one (`creditorName`, optional), is compared with Jaro-Winkler against the rule's threshold. payment-api does not collect
names today, so in practice sanctions matching is by account until it does.

## Velocity inputs
* 60 s count: a Kafka Streams tumbling-window count of `TransferAccepted` per debtor (`velocity-1m`), read by
  interactive query. A burst that straddles a window boundary is split; the busiest window overlapping the trailing
  minute is compared, which errs towards holding. Screening is asynchronous (the command arrives after the event), so
  the whole of a quick burst is already counted when its first transfer is screened: all members of a burst above the
  limit are held, not only the ones past the fifth.
* 24 h amount: a Redis sorted set per debtor, member `transferId|amount`, `ZADD NX` so re-screening a transfer never
  double counts, trimmed on read, key TTL 25 h. Every screened transfer is counted, including ones later rejected.
* If either input is unavailable the command is NOT answered with a guess: a `DependencyUnavailableException` rolls the
  transaction back (no decision, no processed-command row), the error handler retries and dead-letters, and the
  orchestrator's sweeper re-issues the command. Fail closed, never a silent approve.
* A Streams client in ERROR (e.g. its source topic did not exist yet) is rebuilt by a 30 s health check.
* Limitation: interactive queries read the local state store, so a second fraud instance would need query routing
  (commands are keyed by transferId, not debtor). Single instance for now.

## Holds
A held transfer stores the original ScreenTransfer `commandId`, `sagaId` and `correlationId`. Releasing re-emits
`ScreeningApproved` with that commandId plus `releasedBy`, which is exactly what the orchestrator's PAUSED saga matches
on to resume at CAPTURE. Rejecting emits `ScreeningRejected`. The releaser must differ from the maker (token `sub`),
and a hold is decided once, under a row lock. Lifecycle events go to `payments.fraud.holdqueue`.

## New beneficiary
"First transfer to this creditor" is read per debtor/creditor pair and recorded when a transfer is approved (including by
release). A held or rejected transfer does not make the creditor known.

## Four-eyes administration
Rules and sanctions change only through `admin_changes`: one ADMIN proposes, a different ADMIN approves. The database
enforces it (`CHECK decided_by <> requested_by`), the row keeps before/after, and every decision is published to
`payments.audit`. A rule change records the rule version it was based on; approving a stale proposal is a 409. Rules
cannot be created or deleted, only changed, and parameters are validated per rule type (unknown keys, wrong types and
out-of-range values are rejected). Sanctions removal is a soft delete. The hash-chained audit log of ADR-0009 (payment-api
has it) is not replicated here; `admin_changes` plus the audit topic carry the record.

## Metrics
`fraud_decisions_total{decision,rule}` counts each decision once, tagged with the deciding rule ("none" when approved).
