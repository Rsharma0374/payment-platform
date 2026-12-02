# ADR-0007: In-flight settlement account between debit and credit

Status: accepted

## Context
Debiting the debtor and crediting the creditor are two ledger steps with a fraud screen and a possible crash between them.
Posting them in one entry would force the whole transfer into one transaction; posting them separately without a
counter-account would leave the books unbalanced in between.

## Decision
CaptureHold posts `DR debtor, CR IN-FLIGHT`; CreditAccount posts `DR IN-FLIGHT, CR creditor`; a compensation posts the
reversing entry. Every entry balances on its own (checked in code and by a deferred constraint trigger), so the books
balance after every step, and a crash between capture and credit leaves the money visible in one named account instead of
missing. The in-flight account is a SETTLEMENT-type account, one per currency (`payments.ledger.in-flight-accounts`).

## Consequences
* "Where is the money?" always has an answer; the trial-balance endpoint reports the in-flight balance, which must return to
  its starting value once all transfers settle. The load test asserts exactly that.
* Reconciliation reads postings on SETTLEMENT accounts and treats the DR of the CREDIT entry as the settlement (ADR-0016).
* The in-flight account is a single hot row every transfer locks (`SELECT ... FOR UPDATE`, to avoid optimistic retry
  storms). It is the most likely throughput ceiling (docs/benchmarks.md). Sharding it by hash of `transferId` is the planned
  remedy; it was not needed for correctness and has not been built.
