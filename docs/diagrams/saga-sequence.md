# SAGA sequences

## Happy path

```mermaid
sequenceDiagram
  autonumber
  participant C as Client
  participant A as payment-api
  participant O as orchestrator
  participant L as ledger-service
  participant F as fraud-screening
  C->>A: POST /transfers (Idempotency-Key)
  A->>A: tx: insert transfer + outbox(TransferAccepted)
  A-->>C: 202 {transferId}
  A--)O: TransferAccepted
  O->>O: tx: insert saga, step HOLD_FUNDS, outbox(HoldFunds)
  O--)L: HoldFunds
  L->>L: tx: dedupe(commandId), hold, outbox(FundsHeld)
  L--)O: FundsHeld
  O--)F: ScreenTransfer
  F--)O: ScreeningApproved
  O--)L: CaptureHold
  L--)O: HoldCaptured (DR debtor, CR in-flight)
  O--)L: CreditAccount
  L--)O: AccountCredited (DR in-flight, CR creditor)
  O--)A: TransferStatusChanged COMPLETED
  C->>A: GET /transfers/{id} (polls)
  A-->>C: COMPLETED
```

## Fraud hold, then release

```mermaid
sequenceDiagram
  participant O as orchestrator
  participant F as fraud-screening
  participant H as Human (CHECKER / OPS)
  O--)F: ScreenTransfer
  F--)O: ScreeningHeld
  Note over O: saga PAUSED, funds stay held, no command outstanding
  H->>F: POST /fraud/holds/{id}/release (releaser != maker)
  F--)O: ScreeningApproved (releasedBy)
  Note over O: resumes at CAPTURE
```

## Compensation

```mermaid
sequenceDiagram
  participant O as orchestrator
  participant L as ledger-service
  O--)L: CreditAccount
  L--)O: CreditFailed
  O--)L: ReverseCapture (reversing entry, debtor restored)
  L--)O: CaptureReversed
  O--)L: ReleaseHold
  L--)O: HoldReleased
  Note over O: saga FAILED, every effect undone.<br/>If a compensation itself cannot be applied: COMPENSATION_FAILED, needs an operator.
```

A recovery sweeper re-issues the last command of a saga that has had no reply for 60 s; handlers de-duplicate on `commandId`.
