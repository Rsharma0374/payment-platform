-- recon_db (ARCHITECTURE.md sections 11, 12)
CREATE TABLE runs (
    run_id             UUID PRIMARY KEY,
    business_date      DATE        NOT NULL UNIQUE,
    status             TEXT        NOT NULL CHECK (status IN ('RUNNING', 'COMPLETED', 'FAILED')),
    triggered_by       TEXT        NOT NULL,
    ledger_count       INT         NOT NULL DEFAULT 0,
    settlement_count   INT         NOT NULL DEFAULT 0,
    matched_count      INT         NOT NULL DEFAULT 0,
    break_count        INT         NOT NULL DEFAULT 0,
    started_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    finished_at        TIMESTAMPTZ
);

CREATE TABLE breaks (
    break_id                UUID PRIMARY KEY,
    run_id                  UUID        NOT NULL REFERENCES runs (run_id),
    end_to_end_id           TEXT        NOT NULL,
    type                    TEXT        NOT NULL CHECK (type IN
        ('MISSING_IN_SETTLEMENT', 'MISSING_IN_LEDGER', 'AMOUNT_MISMATCH', 'DUPLICATE_IN_SETTLEMENT')),
    ledger_amount_minor     BIGINT,
    settlement_amount_minor BIGINT,
    currency                CHAR(3),
    status                  TEXT        NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'INVESTIGATING', 'RESOLVED')),
    resolution              TEXT,
    resolved_by             TEXT,
    resolved_at             TIMESTAMPTZ,
    created_at              TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX breaks_run_idx ON breaks (run_id);
CREATE INDEX breaks_open_idx ON breaks (status) WHERE status <> 'RESOLVED';
