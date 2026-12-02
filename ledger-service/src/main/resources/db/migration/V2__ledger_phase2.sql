-- Phase 2: append-only grants, stored command replies, adjustments, in-flight settlement account.

-- Runs as the schema owner (ledger_owner); the runtime role is the placeholder ${app_role} (ledger_svc).
-- SECURITY.md A5 / ARCHITECTURE 6.2 invariant 2: the runtime role may only INSERT and SELECT journal data.
-- Corrections are new reversing entries. Every later migration must grant its new tables explicitly.
GRANT USAGE ON SCHEMA public TO ${app_role};
GRANT SELECT, INSERT ON journal_entries, postings TO ${app_role};
GRANT SELECT, INSERT, UPDATE ON accounts, holds, processed_commands, outbox TO ${app_role};
GRANT DELETE ON outbox TO ${app_role};
GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA public TO ${app_role};

-- Replies are stored with the processed command so a redelivered command is answered again
-- (the orchestrator's recovery sweeper re-publishes a command when it never saw the reply).
ALTER TABLE processed_commands ADD COLUMN reply JSONB;

-- Manual adjustments: requested by one OPS user, applied only after a different OPS user approves.
CREATE TABLE adjustments (
    adjustment_id  UUID PRIMARY KEY,
    debit_account  TEXT        NOT NULL REFERENCES accounts (account_id),
    credit_account TEXT        NOT NULL REFERENCES accounts (account_id),
    amount_minor   BIGINT      NOT NULL CHECK (amount_minor > 0),
    currency       CHAR(3)     NOT NULL,
    reason         TEXT        NOT NULL,
    status         TEXT        NOT NULL CHECK (status IN ('PENDING', 'APPLIED', 'REJECTED')),
    requested_by   TEXT        NOT NULL,
    decided_by     TEXT,
    entry_id       UUID,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    decided_at     TIMESTAMPTZ,
    CONSTRAINT adjustments_accounts_differ CHECK (debit_account <> credit_account),
    CONSTRAINT adjustments_two_people CHECK (decided_by IS NULL OR decided_by <> requested_by)
);

GRANT SELECT, INSERT, UPDATE ON adjustments TO ${app_role};

-- ARCHITECTURE 6.3: money parked between capture and credit. One per currency; INR is seeded.
INSERT INTO accounts (account_id, owner_ref, currency, type, status)
VALUES ('ACC-900001', 'system:in-flight', 'INR', 'SETTLEMENT', 'ACTIVE');
