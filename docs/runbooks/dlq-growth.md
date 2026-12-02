# Runbook: DLQ growth

A message reaches `<topic>.dlq` after repeated non-retryable failures (malformed envelope, schema violation, a handler
exception that retries cannot fix). Growth means a producer is emitting something a consumer cannot process, or a consumer
has a defect. Dashboards: *Kafka lag* (listener errors). There is no alert on DLQ topic size yet; watch `kafka-topics.sh --describe` or add one.

## 1. Inspect (OPS token, on the service that consumes the source topic)
```bash
# how many dead letters, per partition
curl -s -H "Authorization: Bearer $OPS_TOKEN" $SERVICE/api/v1/ops/dlq/payments.saga.commands.ledger | jq
# a redacted, truncated preview; `valid` says whether replay would pass schema re-validation
curl -s -H "Authorization: Bearer $OPS_TOKEN" \
  "$SERVICE/api/v1/ops/dlq/payments.saga.commands.ledger/messages?partition=0&fromOffset=0&limit=20" | jq
```
Only source topics listed in that service's `payments.dlq.topics` are accessible; anything else is a 404. The DLQ headers
`kafka_dlt-exception-fqcn` and `-message` (shown in the preview) give the failure.

## 2. Classify
* **Poison** (`valid: false`, or a deterministic exception): replaying will fail again. Fix the producer, leave the message,
  and record it; messages age out after 30 days.
* **Transient** (dependency was down, `valid: true`): fix the dependency, then replay.

## 3. Replay (bounded, audited)
```bash
curl -s -X POST -H "Authorization: Bearer $OPS_TOKEN" -H 'Content-Type: application/json' \
  -d '{"partition":0,"fromOffset":120,"count":50}' $SERVICE/api/v1/ops/dlq/payments.saga.commands.ledger/replay | jq
```
At most 100 per call. Valid messages are republished to the original topic with `x-replayed-by` and `x-replayed-from`
headers; invalid ones stay and are listed under `rejected`. Each call is logged and written to `payments.audit` as
`DlqReplayed`. Replaying twice is safe: consumers de-duplicate on command / event id.

## 4. Verify
The source topic's consumer lag drains, the affected transfers reach a terminal state, and the DLQ stats stop growing.
