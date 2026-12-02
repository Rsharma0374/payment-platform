# Runbook: suspected duplicate payment

**Design reminder.** A duplicate can only arise three ways: the client sent two *different* requests (two idempotency keys),
the idempotency check failed, or the ledger applied one command twice. The second and third are prevented by
`idempotency_keys` (per user/product/key, with a request hash) and `journal_entries.command_id UNIQUE`; this runbook
establishes which one happened.

## 1. Detect
Reconciliation break `DUPLICATE_IN_SETTLEMENT` (`GET /api/v1/recon/runs/{date}`), a customer report, or an alert on
`ledger_entries_total{kind="TRANSFER"}` out of proportion to `payments_transfers_total`.

## 2. Contain
Do not reverse anything yet. If settlement has not been sent, ask the scheme operator to hold the file for that date.

## 3. Diagnose
```sql
-- payments_db: how many transfers share the business reference?
SELECT transfer_id, status, amount_minor, maker_user_id, created_at FROM transfers
WHERE end_to_end_id = :e2e ORDER BY created_at;
-- and did one idempotency key produce them?
SELECT key, user_id, request_hash, response_status, created_at FROM idempotency_keys
WHERE key = :key;
```
* **Two transfers, two keys** -> the client resubmitted. A business duplicate, not a platform fault. Go to 4a.
* **One transfer** -> check the ledger:
```sql
-- ledger_db: entries per transfer; more than one TRANSFER entry per step is the bug
SELECT entry_id, kind, command_id, posted_at FROM journal_entries WHERE transfer_id = :transfer_id ORDER BY posted_at;
```
Expect exactly: one capture entry, one credit entry (and a reversal pair only if the transfer failed). Anything else is a
platform defect: preserve the rows, the saga steps (`saga_db.saga_steps`), and the trace, and open a SEV-1.

## 4. Fix
a. **Client duplicate.** Reverse the second transfer through the ledger's four-eyes path: `POST $LEDGER/api/v1/adjustments`
(OPS) with debit = creditor, credit = debtor, the amount and a reason that cites both transfer ids; a *different* OPS user
calls `POST /api/v1/adjustments/{id}/approve`. Never re-run a transfer to "fix" one.
b. **Platform duplicate.** Same adjustment mechanism for the money; the code fix goes through the normal pipeline.

## 5. Verify
`GET $LEDGER/api/v1/ledger/trial-balance` -> `balanced: true`. Re-run reconciliation for the date
(`POST /api/v1/recon/runs`, idempotent) and confirm the break resolves.

## 6. Afterwards
Record the audit trail (`GET $API/api/v1/audit/verify` must report an intact chain), add a regression test, and note it in
SECURITY.md Part B if it exposed a control failure.
