# Runbook: balance drift alert

**What it means.** An account's cached `posted_balance` differs from `SUM(CR) - SUM(DR)` over its postings (invariant 3), or the
books are otherwise inconsistent. The postings are the truth; the cached balance is a derived value. The nightly job
(02:00) increments `ledger_balance_drift_total` and logs the account ids; the trial balance shows the same live.

## 1. Detect and contain
```bash
curl -s -H "Authorization: Bearer $OPS_TOKEN" $LEDGER/api/v1/ledger/trial-balance | jq
```
`balanced: false` or a non-empty `driftAccounts`. There is no API to freeze an account today (status `FROZEN` is honoured by the ledger but set only in the database), so
containment is operational: pause the affected customer's channel, or stop `payments-payment-api` if the drift is widespread.
A freeze endpoint is a worthwhile follow-up.

## 2. Diagnose (ledger_db, read-only)
```sql
SELECT a.account_id, a.posted_balance,
       COALESCE(SUM(CASE p.direction WHEN 'CR' THEN p.amount_minor ELSE -p.amount_minor END), 0) AS from_postings
FROM accounts a LEFT JOIN postings p ON p.account_id = a.account_id
WHERE a.account_id = :account GROUP BY a.account_id, a.posted_balance;
```
* `held_balance` vs ACTIVE holds: `SELECT SUM(amount_minor) FROM holds WHERE account_id=:a AND status='ACTIVE'`.
* The application role cannot update postings, so the usual causes are a manual change made with the owner role, a restore
  from backup taken between the entry and the balance update, or a code defect in the balance update. Check the
  deployment log and `pg_stat_statements` / audit for owner-role sessions first.

## 3. Fix
Postings stay as they are. Correct the cached balance **only** through a reviewed, owner-role maintenance script that sets
`posted_balance` to the value derived from postings, executed by two people, with the statement and before/after values
attached to the incident. Never delete or alter postings or journal entries.

## 4. Verify
Trial balance `balanced: true` and `driftAccounts: []`; the next nightly run adds no increments. 

## 5. Afterwards
If the cause was a code defect, add a test that reproduces it (the balance-drift IT is the model) and register a finding.
