# Runbook: stuck saga

A saga is **stuck** when it is `RUNNING` or `COMPENSATING` with no reply for much longer than the 60 s the recovery sweeper
waits, or when many accumulate (`saga_active` rising while `rate(saga_ended_total)` is flat).

## 1. Detect
Grafana *SAGA states*; `saga_command_resent_total` rising means the sweeper is working but replies are not arriving.

## 2. Diagnose (saga_db, read-only)
```sql
SELECT saga_id, transfer_id, current_step, status, attempts, last_command_sent_at, failure_reason
FROM sagas WHERE status IN ('RUNNING','COMPENSATING','PAUSED')
ORDER BY last_command_sent_at NULLS LAST LIMIT 50;
```
| Status / symptom | Meaning | Action |
|---|---|---|
| `PAUSED` | waiting on a human: the fraud screen held it | `GET /api/v1/fraud/holds`, a CHECKER or OPS (not the maker) releases or rejects |
| `RUNNING`, all stuck at the same step | the participant is down or lagging | check that service's health on its management port, then Kafka lag (*Kafka lag* dashboard) |
| `RUNNING`, `attempts` climbing | transient ledger contention | usually self-heals; bounded by `max-command-attempts` (5) |
| `COMPENSATION_FAILED` | a compensation could not be applied; money may be parked | step 4 |

Look for the poison message: `GET $SERVICE/api/v1/ops/dlq/{topic}` (OPS) on the consuming service. If the command is in the
DLQ, go to the DLQ runbook.

## 3. Fix
* Participant down: restart it (`systemctl restart payments-<svc>`); the sweeper re-issues the outstanding command and the
  handler de-duplicates, so nothing is applied twice.
* Do **not** edit `sagas` rows by hand. If a saga cannot progress, fix the cause and let the sweeper continue.

## 4. COMPENSATION_FAILED
Money is parked, not lost. In the ledger the in-flight account (`ACC-900001` by default) holds it:
`GET $LEDGER/api/v1/ledger/trial-balance` shows `inFlightBalance`. Identify the transfer's entries
(`journal_entries WHERE transfer_id = ...`), correct the cause of the failed compensation, and complete the reversal with a
two-approver adjustment (`POST /api/v1/adjustments`, then `/approve` by a different OPS user). Sagas in this state are never
archived.

## 5. Verify
The transfer reaches a terminal state in `GET $API/api/v1/transfers/{id}`; `inFlightBalance` returns to its baseline and
`saga_active` falls.
