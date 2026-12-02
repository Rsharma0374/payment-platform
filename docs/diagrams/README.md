# Diagrams

Mermaid, rendered by GitHub and most IDEs. They describe what the code does today; if you change a state machine, change
the diagram in the same commit.

| File | Shows |
|---|---|
| [system-context.md](system-context.md) | services, stores, topics and who talks to whom |
| [transfer-states.md](transfer-states.md) | transfer status machine owned by payment-api |
| [saga-sequence.md](saga-sequence.md) | happy path, fraud hold, and compensation |
| [outbox-and-idempotency.md](outbox-and-idempotency.md) | atomic write + publish, de-duplication, DLQ replay |
| [ledger-flow.md](ledger-flow.md) | how a transfer moves money through the in-flight account |
