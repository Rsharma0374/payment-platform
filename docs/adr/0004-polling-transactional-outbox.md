# ADR-0004: Polling transactional outbox instead of Debezium CDC

Status: accepted

## Context
A service must change its database and publish an event atomically; a dual write to Postgres and Kafka cannot be made
atomic. The platform must also run as plain processes on one host, with no CDC infrastructure.

## Decision
Every producing service writes the event to its own `outbox` table in the same transaction as the business change
(`OutboxWriter` is `Propagation.MANDATORY`, so it cannot be called outside a transaction). A relay in `common` polls every
200 ms, takes rows with `FOR UPDATE SKIP LOCKED`, publishes them with the idempotent producer (`acks=all`) and marks them.

## Consequences
* Delivery is **at least once**. Every consumer de-duplicates on `commandId` / `eventId` inside the same transaction as its
  business write (`processed_commands`, `processed_replies`, `processed_events`); this is what makes retries, the recovery
  sweeper, DLQ replay and relay crashes safe.
* Added latency is bounded by the poll interval; the relay publishes a batch in a pipeline and acks in order (ADR-0017).
* Per-key ordering is preserved because the idempotent producer keeps order per partition and keys are `transferId`.
* Kafka being down degrades, not breaks, the service: events pile up in the outbox and health reports `DEGRADED`.
* Swapping to Debezium later changes only the relay.
