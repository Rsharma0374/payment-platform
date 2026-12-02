-- payments_db (ARCHITECTURE.md sections 5, 8, 10, 12)
CREATE TABLE transfers (
    transfer_id      UUID PRIMARY KEY,
    end_to_end_id    TEXT        NOT NULL,
    debtor_account   TEXT        NOT NULL,
    creditor_account TEXT        NOT NULL,
    amount_minor     BIGINT      NOT NULL CHECK (amount_minor > 0),
    currency         CHAR(3)     NOT NULL,
    remittance_info  VARCHAR(140),
    status           TEXT        NOT NULL,
    status_reason    TEXT,
    maker_user_id    TEXT        NOT NULL,
    owner_ref        TEXT        NOT NULL,
    correlation_id   TEXT,
    expires_at       TIMESTAMPTZ,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    version          BIGINT      NOT NULL DEFAULT 0,
    CONSTRAINT transfers_e2e_unique UNIQUE (maker_user_id, end_to_end_id),
    CONSTRAINT transfers_debtor_creditor_differ CHECK (debtor_account <> creditor_account)
);
CREATE INDEX transfers_status_idx ON transfers (status, created_at);
CREATE INDEX transfers_owner_idx ON transfers (owner_ref, created_at DESC);
CREATE INDEX transfers_pending_expiry_idx ON transfers (expires_at) WHERE status = 'PENDING_APPROVAL';

CREATE TABLE approvals (
    approval_id     UUID PRIMARY KEY,
    transfer_id     UUID        NOT NULL REFERENCES transfers (transfer_id),
    checker_user_id TEXT        NOT NULL,
    decision        TEXT        NOT NULL CHECK (decision IN ('APPROVED', 'REJECTED')),
    reason          TEXT,
    decided_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX approvals_transfer_idx ON approvals (transfer_id);

CREATE TABLE idempotency_keys (
    key             TEXT        NOT NULL,
    user_id         TEXT        NOT NULL,
    product         TEXT        NOT NULL,
    request_hash    TEXT        NOT NULL,
    response_status INT,
    response_body   JSONB,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (key, user_id, product)
);
CREATE INDEX idempotency_keys_created_idx ON idempotency_keys (created_at);

CREATE TABLE audit_log (
    id            BIGSERIAL PRIMARY KEY,
    actor         TEXT        NOT NULL,
    action        TEXT        NOT NULL,
    resource_type TEXT        NOT NULL,
    resource_id   TEXT        NOT NULL,
    occurred_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    client_ip     TEXT,
    correlation_id TEXT,
    before_state  JSONB,
    after_state   JSONB,
    prev_hash     CHAR(64)    NOT NULL,
    row_hash      CHAR(64)    NOT NULL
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

CREATE TABLE processed_events (
    event_id      UUID PRIMARY KEY,
    processed_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
