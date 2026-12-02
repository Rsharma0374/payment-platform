# ADR-0014: Orchestrator design choices (Phase 4)

Status: accepted

## The state machine is a pure function
`SagaTransitions.decide(step, status, replyType, reason, attempts, max)` returns what to do; `SagaService` performs it
(DB writes plus outbox rows in one transaction). The ARCHITECTURE 5.2 table is therefore verified row by row by a
parameterised unit test, independent of Kafka and Postgres.

## Replies are matched on `commandId`
A reply is applied only if its echoed `commandId` equals the saga's `last_command_id`; anything else is stale and
ignored. Duplicate deliveries are also dropped on `event_id` (`processed_replies`). The ledger re-sends a *stored*
reply with a fresh event id when it sees a duplicate command, so both guards are needed.

## Transient failures need a NEW command id
The ledger stores each command's reply against its `commandId` and replays it for duplicates. A `CONTENTION` failure
replayed under the same id would therefore be permanent, so the orchestrator re-issues the step with a new command
id (up to `max-command-attempts`, default 5), then treats it as a real failure. The recovery sweeper is different:
it re-sends the *same* command id because the cause there is a lost message, not a failed attempt.

## Re-sending a command
`outbox.event_id` is unique, so a re-send writes a new outbox row (new row id) around the unchanged envelope.
`OutboxWriter.write(topic, key, event, outboxEventId)` was added to `common` for this.

## Fraud hold
`ScreeningHeld` pauses the saga (`PAUSED`, no command outstanding, ignored by the sweeper) and reports
`FRAUD_HOLD`. The later `ScreeningApproved` / `ScreeningRejected` carries the *original* ScreenTransfer commandId, so it
matches `last_command_id`; approval resumes at CAPTURE, rejection runs ReleaseHold. The held SCREEN step is finished a
second time with the real outcome, so the audit row ends COMPLETED or FAILED rather than staying HELD, and its
duration is counted once.

## Compensation
Failure at SCREEN or CAPTURE runs ReleaseHold; failure at CREDIT runs ReverseCapture (a reversing entry, never a
delete); failure at HOLD_FUNDS has nothing to undo. A compensation that fails for a non-transient reason ends the
saga `COMPENSATION_FAILED`: the transfer is reported FAILED with the reason, `TransferFailed` carries
`compensationFailed=true`, and `saga_ended_total{status="COMPENSATION_FAILED"}` is the alert signal. Such sagas are
not retried automatically because the cause is not transient and money may be parked.

## Ownership check
`HoldFunds` carries `ownerRef = makerUserId` when the transfer's `ownerCheck` is `ENFORCE` and omits it for
OPS-initiated transfers (ADR-0013); the ledger rejects with `ACCOUNT_NOT_OWNED`.

## Status events
After each step the orchestrator emits `TransferStatusChanged` (FUNDS_HELD, SCREENED, FRAUD_HOLD, CAPTURED, CREDITED,
COMPLETED, FAILED+reason) on `payments.transfer.status`, and `TransferCompleted` / `TransferFailed` on
`payments.transfer.events` (the orchestrator skips its own events on that topic). All are keyed by `transferId`, so
payment-api applies them in order.

## Not done here
Custom OpenTelemetry spans `saga.step.<name>` and the archive of finished sagas after 90 days are Phase 7.
