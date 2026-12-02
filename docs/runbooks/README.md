# Runbooks

Five situations SECURITY A10 requires a written procedure for. Each follows the same shape: **detect, contain, diagnose,
fix, verify, afterwards**. Every endpoint named exists today; `$LEDGER` is `http://localhost:10012`, `$API` is
`http://localhost:10010`, tokens are RS256 JWTs from UAM for the stated role. SQL is for a read-only session on the
service's own database; never `UPDATE`/`DELETE` ledger tables by hand (the application role cannot, and the owner role
must not).

| Runbook | Trigger |
|---|---|
| [duplicate-payment.md](duplicate-payment.md) | a customer or reconciliation says money moved twice |
| [stuck-saga.md](stuck-saga.md) | transfers stay in a non-terminal state; `saga_active` rises |
| [balance-drift.md](balance-drift.md) | `ledger_balance_drift_total` increments or the trial balance is not balanced |
| [dlq-growth.md](dlq-growth.md) | messages accumulating on a `*.dlq` topic |
| [compromised-token.md](compromised-token.md) | a token, key or service-account credential may have leaked |

Metrics and dashboards: Grafana folder *Payments* (*Payments overview*, *SAGA states*, *Ledger*, *Kafka lag*).
Traces: Jaeger, search `saga.step.*` or by `transfer.id`. Logs are JSON with `correlationId`, `transferId`, `sagaId`.
