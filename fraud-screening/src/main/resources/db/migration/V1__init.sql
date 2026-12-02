-- fraud_db (ARCHITECTURE.md section 9)
CREATE TABLE rules (
    rule_id    UUID PRIMARY KEY,
    type       TEXT        NOT NULL UNIQUE,
    params     JSONB       NOT NULL DEFAULT '{}'::jsonb,
    action     TEXT        NOT NULL CHECK (action IN ('APPROVE', 'HOLD', 'REJECT')),
    enabled    BOOLEAN     NOT NULL DEFAULT TRUE,
    priority   INT         NOT NULL,
    version    BIGINT      NOT NULL DEFAULT 0,
    updated_by TEXT        NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE sanctions_list (
    id          BIGSERIAL PRIMARY KEY,
    name        TEXT        NOT NULL,
    account_ref TEXT,
    active      BOOLEAN     NOT NULL DEFAULT TRUE,
    added_by    TEXT        NOT NULL,
    added_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE decisions (
    decision_id UUID PRIMARY KEY,
    transfer_id UUID        NOT NULL,
    decision    TEXT        NOT NULL CHECK (decision IN ('APPROVED', 'HELD', 'REJECTED')),
    rules_fired JSONB       NOT NULL DEFAULT '[]'::jsonb,
    decided_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX decisions_transfer_idx ON decisions (transfer_id);

CREATE TABLE holds (
    hold_id     UUID PRIMARY KEY,
    transfer_id UUID        NOT NULL UNIQUE,
    maker_user_id TEXT,
    status      TEXT        NOT NULL CHECK (status IN ('OPEN', 'RELEASED', 'REJECTED')),
    reason      TEXT,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    resolved_by TEXT,
    resolved_at TIMESTAMPTZ,
    resolution  TEXT
);
CREATE INDEX holds_open_idx ON holds (created_at) WHERE status = 'OPEN';

CREATE TABLE processed_commands (
    command_id      UUID PRIMARY KEY,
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
