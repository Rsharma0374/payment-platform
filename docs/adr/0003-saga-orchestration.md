# ADR-0003: SAGA orchestration (central state machine) over choreography

Status: accepted

## Context
A transfer is five ordered steps (hold, screen, capture, credit, complete) across the ledger and fraud screening, with two
human pauses (maker-checker, fraud hold) and compensation for every step.

## Decision
A single orchestrator owns the flow. One `sagas` row per transfer holds the current step and status; the next command is
chosen by a pure function `SagaTransitions.decide(step, status, reply, reason, attempts, maxAttempts)`, so the whole table
of transitions is unit-testable without a database or Kafka. Participants only execute commands and reply.

## Consequences
* One place to read, test, recover and explain the flow; compensation is the same machine run backwards.
* The orchestrator is a coupling point and a throughput limit; it is stateless between messages (state is in its DB) and can
  be scaled by partition.
* A recovery sweeper re-issues the last command of any saga with no reply for 60 s. That is safe only because every
  command handler is idempotent on `commandId` (ADR-0004).
* A fraud hold is a pause, not a failure: the saga is `PAUSED` and resumes at CAPTURE when a human releases it.
* Details and the tradeoffs found while building it: ADR-0014.
