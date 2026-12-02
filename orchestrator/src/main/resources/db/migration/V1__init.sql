-- saga_db (ARCHITECTURE.md section 5.2)
CREATE TABLE sagas (
    saga_id              UUID PRIMARY KEY,
    transfer_id          UUID        NOT NULL UNIQUE,
    current_step         TEXT        NOT NULL,
    status               TEXT        NOT NULL,
    last_command_id      UUID,
    last_command_sent_at TIMESTAMPTZ,
    attempts             INT         NOT NULL DEFAULT 0,
    correlation_id       TEXT,
    failure_reason       TEXT,
    version              BIGINT      NOT NULL DEFAULT 0,
    created_at           TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at           TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX sagas_recovery_idx ON sagas (last_command_sent_at)
    WHERE status IN ('RUNNING', 'COMPENSATING');

CREATE TABLE saga_steps (
    id           BIGSERIAL PRIMARY KEY,
    saga_id      UUID        NOT NULL REFERENCES sagas (saga_id),
    step         TEXT        NOT NULL,
    direction    TEXT        NOT NULL CHECK (direction IN ('FORWARD', 'COMPENSATION')),
    status       TEXT        NOT NULL,
    command_id   UUID,
    started_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    completed_at TIMESTAMPTZ,
    detail       JSONB
);
CREATE INDEX saga_steps_saga_idx ON saga_steps (saga_id, id);

CREATE TABLE processed_replies (
    event_id      UUID PRIMARY KEY,
    processed_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE processed_events (
    event_id      UUID PRIMARY KEY,
    processed_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE outbox (
    id           BIGSERIAL PRIMARY KEY,
    event_id     UUID        NOT NULL UNIQUE,
    topic        TEXT        NOT NULL,
    key          TEXT        NOT NULL,
    payload      JSONB       NOT NULL,
    headers      JSONB       NOT NULL DEFAULT '{}'::jsonb,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    published_at TIMESTAMPTZ
);
CREATE INDEX outbox_unpublished_idx ON outbox (id) WHERE published_at IS NULL;
