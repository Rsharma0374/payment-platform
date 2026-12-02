-- Whether the ledger must verify that the debtor account belongs to the maker (A3).
-- ENFORCE for MAKER submissions; SKIP for OPS-initiated transfers.
ALTER TABLE transfers ADD COLUMN owner_check TEXT NOT NULL DEFAULT 'ENFORCE'
    CHECK (owner_check IN ('ENFORCE', 'SKIP'));
