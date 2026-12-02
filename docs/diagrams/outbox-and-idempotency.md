# Outbox, de-duplication and DLQ replay

```mermaid
sequenceDiagram
  participant S as Service (handler)
  participant DB as Service DB
  participant R as Outbox relay
  participant K as Kafka
  participant N as Next consumer
  S->>DB: BEGIN
  S->>DB: business write
  S->>DB: INSERT outbox row (same tx)
  S->>DB: COMMIT
  loop every 200 ms
    R->>DB: SELECT unpublished ... FOR UPDATE SKIP LOCKED
    R->>K: send batch (idempotent producer, acks=all), await acks in order
    R->>DB: UPDATE published_at (one statement)
  end
  K--)N: message (at least once)
  N->>N: BEGIN; INSERT processed_* ON CONFLICT (id) DO NOTHING
  alt first time
    N->>N: business write + outbox row
  else duplicate
    N->>N: skip, still ack
  end
  N->>N: COMMIT, then ack
  Note over N,K: 3 failures with a non-retryable error: message goes to <topic>.dlq
```

## DLQ replay (OPS)

```mermaid
flowchart LR
  dlq[(topic.dlq)] -->|GET /api/v1/ops/dlq/topic/messages: redacted preview| ops([OPS])
  ops -->|POST replay partition, offset, count| svc[service DLQ API]
  svc -->|re-validate envelope| chk{valid?}
  chk -- yes --> src[(original topic, x-replayed-by header)]
  chk -- no --> stay[stays in DLQ, reported as rejected]
  svc --> audit[(payments.audit: DlqReplayed via outbox)]
```

Replay is safe to repeat: consumers de-duplicate, and a message that fails again returns to the DLQ.
