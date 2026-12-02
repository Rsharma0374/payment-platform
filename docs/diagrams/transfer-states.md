# Transfer states (owned by payment-api)

```mermaid
stateDiagram-v2
  [*] --> PENDING_APPROVAL: POST /transfers (amount >= threshold)
  [*] --> ACCEPTED: POST /transfers (below threshold)
  PENDING_APPROVAL --> ACCEPTED: approve (CHECKER, sub != maker)
  PENDING_APPROVAL --> REJECTED: reject
  PENDING_APPROVAL --> EXPIRED: approval window elapsed
  ACCEPTED --> FUNDS_HELD: orchestrator reports
  FUNDS_HELD --> SCREENED
  FUNDS_HELD --> FRAUD_HOLD: screening held
  SCREENED --> CAPTURED
  FRAUD_HOLD --> CAPTURED: released by a human
  FRAUD_HOLD --> FAILED: rejected, hold released
  CAPTURED --> CREDITED
  CREDITED --> COMPLETED
  ACCEPTED --> FAILED: hold rejected
  FUNDS_HELD --> FAILED: screening rejected, compensated
  SCREENED --> FAILED: capture failed, compensated
  CAPTURED --> FAILED: credit failed, capture reversed
  REJECTED --> [*]
  EXPIRED --> [*]
  COMPLETED --> [*]
  FAILED --> [*]
```

`payment-api` is the only writer of `transfers.status`. It applies `TransferStatusChanged` events from the orchestrator
idempotently and refuses to move a terminal transfer.
