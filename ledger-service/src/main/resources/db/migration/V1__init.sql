-- ledger_db (ARCHITECTURE.md section 6)
CREATE TABLE accounts (
    account_id     TEXT PRIMARY KEY,
    owner_ref      TEXT        NOT NULL,
    currency       CHAR(3)     NOT NULL,
    type           TEXT        NOT NULL CHECK (type IN ('CUSTOMER', 'SETTLEMENT', 'FEES', 'SUSPENSE')),
    status         TEXT        NOT NULL CHECK (status IN ('ACTIVE', 'FROZEN', 'CLOSED')),
    posted_balance BIGINT      NOT NULL DEFAULT 0,
    held_balance   BIGINT      NOT NULL DEFAULT 0 CHECK (held_balance >= 0),
    version        BIGINT      NOT NULL DEFAULT 0,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    -- invariant 4: available = posted - held >= 0 for customer accounts
    CONSTRAINT accounts_customer_available_nonneg
        CHECK (type <> 'CUSTOMER' OR posted_balance - held_balance >= 0)
);
CREATE INDEX accounts_owner_idx ON accounts (owner_ref);

CREATE TABLE holds (
    hold_id      UUID PRIMARY KEY,
    account_id   TEXT        NOT NULL REFERENCES accounts (account_id),
    amount_minor BIGINT      NOT NULL CHECK (amount_minor > 0),
    currency     CHAR(3)     NOT NULL,
    transfer_id  TEXT        NOT NULL,
    status       TEXT        NOT NULL CHECK (status IN ('ACTIVE', 'CAPTURED', 'RELEASED')),
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    resolved_at  TIMESTAMPTZ
);
CREATE INDEX holds_transfer_idx ON holds (transfer_id);
CREATE INDEX holds_active_idx ON holds (account_id) WHERE status = 'ACTIVE';

CREATE TABLE journal_entries (
    entry_id          UUID PRIMARY KEY,
    transfer_id       TEXT,
    kind              TEXT        NOT NULL CHECK (kind IN ('TRANSFER', 'REVERSAL', 'FEE', 'ADJUSTMENT')),
    reverses_entry_id UUID REFERENCES journal_entries (entry_id),
    description       TEXT,
    posted_at         TIMESTAMPTZ NOT NULL,
    created_by        TEXT        NOT NULL,
    command_id        UUID        NOT NULL UNIQUE
);
CREATE INDEX journal_entries_transfer_idx ON journal_entries (transfer_id);

CREATE TABLE postings (
    posting_id   BIGSERIAL PRIMARY KEY,
    entry_id     UUID        NOT NULL REFERENCES journal_entries (entry_id),
    account_id   TEXT        NOT NULL REFERENCES accounts (account_id),
    direction    CHAR(2)     NOT NULL CHECK (direction IN ('DR', 'CR')),
    amount_minor BIGINT      NOT NULL CHECK (amount_minor > 0),
    currency     CHAR(3)     NOT NULL,
    seq          INT         NOT NULL,
    UNIQUE (entry_id, seq)
);
CREATE INDEX postings_account_idx ON postings (account_id, posting_id);

-- invariant 1: every journal entry balances (checked at commit, deferred)
CREATE FUNCTION assert_entry_balanced() RETURNS trigger AS $$
DECLARE
    dr BIGINT;
    cr BIGINT;
BEGIN
    SELECT COALESCE(SUM(amount_minor) FILTER (WHERE direction = 'DR'), 0),
           COALESCE(SUM(amount_minor) FILTER (WHERE direction = 'CR'), 0)
      INTO dr, cr
      FROM postings WHERE entry_id = NEW.entry_id;
    IF dr = 0 AND cr = 0 THEN
        RAISE EXCEPTION 'Journal entry % has no postings', NEW.entry_id
            USING ERRCODE = 'check_violation';
    END IF;
    IF dr <> cr THEN
        RAISE EXCEPTION 'Journal entry % is unbalanced: DR=% CR=%', NEW.entry_id, dr, cr
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE CONSTRAINT TRIGGER journal_entries_balanced
    AFTER INSERT ON journal_entries
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION assert_entry_balanced();

CREATE CONSTRAINT TRIGGER postings_balanced
    AFTER INSERT ON postings
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION assert_entry_balanced();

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
