# ADR-0008: Kafka Streams for velocity windows; Redis for 24 h aggregates

Status: accepted

## Context
Fraud rules need two kinds of history per debtor: how many transfers in the last minute (a short, high-rate window) and how
much in the last 24 hours (a longer, amount-based sum).

## Decision
The 60 s count is a Kafka Streams tumbling-window aggregation over `payments.transfer.events`, read by interactive query when
a screening command arrives. The 24 h cumulative amount is a Redis sorted set per debtor (score = time, member =
`transferId|amount`, added with `ZADD NX` so re-screening a transfer never counts it twice), which is cheap to read and survives a
Streams state loss.

## Consequences
* The Streams store is local, so `fraud-screening` runs as a single instance (ADR-0015); scaling it out needs a shared
  state or a partition-aware router.
* If either input is unavailable the screening command is not answered with a guess: a `DependencyUnavailableException`
  rolls the message back and it is retried (ADR-0015). A Redis outage stalls screening; it never approves blindly and never
  touches the ledger.
* The windows are testable without a broker (`TopologyTestDriver`).
* Load tests must not hammer one debtor, or they test the hold queue instead of the transfer path.
