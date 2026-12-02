-- Replies are stored with the processed command so a redelivered ScreenTransfer is answered again.
ALTER TABLE processed_commands ADD COLUMN reply JSONB;

-- A hold must remember the ScreenTransfer command it answers: releasing it re-emits ScreeningApproved with that
-- commandId so the orchestrator can match the reply and resume the paused saga. (holds is empty before Phase 5.)
ALTER TABLE holds
    ADD COLUMN command_id       UUID    NOT NULL,
    ADD COLUMN saga_id          TEXT,
    ADD COLUMN correlation_id   TEXT,
    ADD COLUMN debtor_account   TEXT    NOT NULL,
    ADD COLUMN creditor_account TEXT    NOT NULL,
    ADD COLUMN amount_minor     BIGINT  NOT NULL,
    ADD COLUMN currency         CHAR(3) NOT NULL,
    ADD COLUMN decision_id      UUID;

-- A sanctions entry may identify the party by name, by account, or both (real lists are often account-only).
ALTER TABLE sanctions_list ALTER COLUMN name DROP NOT NULL;
ALTER TABLE sanctions_list ADD CONSTRAINT sanctions_identifies_party
    CHECK ((name IS NOT NULL AND btrim(name) <> '') OR (account_ref IS NOT NULL AND btrim(account_ref) <> ''));

-- NEW_BENEFICIARY_HIGH_VALUE: a creditor this debtor has already paid (an approved transfer) is no longer new.
CREATE TABLE beneficiaries (
    debtor_account    TEXT        NOT NULL,
    creditor_account  TEXT        NOT NULL,
    first_transfer_id TEXT        NOT NULL,
    first_approved_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (debtor_account, creditor_account)
);

-- Four-eyes changes to rules and the sanctions list (SECURITY A5): one ADMIN proposes, a different ADMIN applies.
-- The row is the audit record: who, what, before/after, when. The CHECK makes "two people" a database fact.
CREATE TABLE admin_changes (
    change_id    UUID PRIMARY KEY,
    target       TEXT        NOT NULL CHECK (target IN ('RULE', 'SANCTION')),
    operation    TEXT        NOT NULL CHECK (operation IN ('UPDATE', 'ADD', 'REMOVE')),
    subject      TEXT        NOT NULL,
    proposed     JSONB       NOT NULL,
    before_state JSONB,
    after_state  JSONB,
    base_version BIGINT,
    reason       TEXT        NOT NULL,
    status       TEXT        NOT NULL CHECK (status IN ('PENDING', 'APPLIED', 'REJECTED')),
    requested_by TEXT        NOT NULL,
    decided_by   TEXT,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    decided_at   TIMESTAMPTZ,
    CONSTRAINT admin_changes_two_people CHECK (decided_by IS NULL OR decided_by <> requested_by)
);
CREATE INDEX admin_changes_status_idx ON admin_changes (status, created_at);

-- Default rule set (ARCHITECTURE section 9). Amounts are minor units: INR 5,00,000 = 50,000,000 paise.
-- Lower priority number is evaluated first. A single transfer of INR 10,00,000 or more also exceeds the INR 5,00,000
-- 24 h limit, so SINGLE_AMOUNT is ranked ahead of the velocity rules: the most specific cause is reported first.
INSERT INTO rules (rule_id, type, params, action, enabled, priority, updated_by) VALUES
    (gen_random_uuid(), 'SANCTIONS',                  '{"threshold": 0.92}',               'REJECT', TRUE, 10, 'system:seed'),
    (gen_random_uuid(), 'VELOCITY_COUNT',             '{"maxCount": 5}',                   'HOLD',   TRUE, 30, 'system:seed'),
    (gen_random_uuid(), 'VELOCITY_AMOUNT',            '{"maxAmountMinor": 50000000}',      'HOLD',   TRUE, 40, 'system:seed'),
    (gen_random_uuid(), 'SINGLE_AMOUNT',              '{"thresholdMinor": 100000000}',     'HOLD',   TRUE, 20, 'system:seed'),
    (gen_random_uuid(), 'NEW_BENEFICIARY_HIGH_VALUE', '{"thresholdMinor": 10000000}',      'HOLD',   TRUE, 50, 'system:seed');
