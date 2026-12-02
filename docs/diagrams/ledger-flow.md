# Ledger flow

```mermaid
flowchart TB
  subgraph hold[HoldFunds]
    h1[debtor.held_balance += amount] --> h2[holds row ACTIVE]
  end
  subgraph capture[CaptureHold]
    c1[hold CAPTURED] --> c2["entry: DR debtor, CR IN-FLIGHT"]
  end
  subgraph credit[CreditAccount]
    d1["entry: DR IN-FLIGHT, CR creditor"]
  end
  subgraph undo[Compensation]
    u1[ReleaseHold: hold RELEASED, held_balance -= amount]
    u2["ReverseCapture: entry kind=REVERSAL, DR IN-FLIGHT, CR debtor"]
  end
  hold --> capture --> credit
  capture -. credit failed .-> u2
  hold -. screening rejected .-> u1
```

Invariants (each has a test): every entry balances (code **and** deferred constraint trigger); journal and postings are
append-only for the application role; `posted_balance = SUM(CR) - SUM(DR)` per account; `held_balance = SUM(ACTIVE holds)`;
available = posted - held >= 0 on customer accounts; every command is applied at most once (`journal_entries.command_id UNIQUE`).
`GET /api/v1/ledger/trial-balance` reports them live.
