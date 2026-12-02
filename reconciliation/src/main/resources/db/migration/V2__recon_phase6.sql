-- Run bookkeeping for ARCHITECTURE section 11 and SECURITY A1 (settlement file integrity).
ALTER TABLE runs
    ADD COLUMN settlement_checksum   TEXT,                 -- sha256 of the settlement file this run matched against
    ADD COLUMN failure_reason        TEXT,
    ADD COLUMN ignored_count         INT    NOT NULL DEFAULT 0,   -- settlement rows that are not SETTLED
    ADD COLUMN ledger_total_minor    BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN settlement_total_minor BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN accepted_changed_file BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN run_count             INT    NOT NULL DEFAULT 1;   -- how many times this date has been (re)run

-- One break per (run, payment, type): this is what makes re-running a date idempotent.
ALTER TABLE breaks ADD CONSTRAINT breaks_unique_per_run UNIQUE (run_id, end_to_end_id, type);
ALTER TABLE breaks ADD COLUMN updated_at TIMESTAMPTZ NOT NULL DEFAULT now();
ALTER TABLE breaks ADD COLUMN detail TEXT;

-- Every status change of a break, who made it and why (OPEN -> INVESTIGATING -> RESOLVED).
CREATE TABLE break_events (
    id          BIGSERIAL PRIMARY KEY,
    break_id    UUID        NOT NULL REFERENCES breaks (break_id),
    from_status TEXT,
    to_status   TEXT        NOT NULL,
    actor       TEXT        NOT NULL,
    note        TEXT,
    at          TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX break_events_break_idx ON break_events (break_id, id);
