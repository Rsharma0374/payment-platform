-- Reconciliation matches the ledger against the scheme's settlement file by endToEndId (ARCHITECTURE section 11).
-- The orchestrator now passes it on the capture / credit / reverse commands; legacy entries keep NULL.
-- journal_entries stays append-only for the application role: adding a column is DDL by the schema owner.
ALTER TABLE journal_entries ADD COLUMN end_to_end_id TEXT;
CREATE INDEX journal_entries_e2e_idx ON journal_entries (end_to_end_id) WHERE end_to_end_id IS NOT NULL;
