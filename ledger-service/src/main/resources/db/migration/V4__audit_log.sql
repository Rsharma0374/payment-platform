-- SEC-08 (ADR-0018): a tamper-evident audit_log, append-only for the runtime role (as the journal is).
-- Runs as the schema owner (ledger_owner); the runtime role is the placeholder ${app_role} (ledger_svc).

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

GRANT SELECT, INSERT ON audit_log TO ${app_role};
GRANT USAGE, SELECT ON SEQUENCE audit_log_id_seq TO ${app_role};
