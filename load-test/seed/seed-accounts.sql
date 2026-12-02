-- Load-test fixtures for ledger_db. Run as ledger_owner (dev only: it writes balanced journal entries directly,
-- bypassing the API, so thousands of accounts can be funded in a second). Idempotent: existing accounts are skipped.
--   psql -v pool=5000 -v start=3000000 -v funding=10000000 -f seed-accounts.sql ledger_db
\set ON_ERROR_STOP on
BEGIN;

-- the two system accounts every transfer needs (the in-flight id matches payments.ledger.in-flight-accounts)
INSERT INTO accounts (account_id, owner_ref, currency, type, status) VALUES
    ('ACC-800000', 'system:funding',  'INR', 'SUSPENSE', 'ACTIVE'),
    ('ACC-900001', 'system:inflight', 'INR', 'SETTLEMENT', 'ACTIVE')
ON CONFLICT DO NOTHING;

CREATE TEMP TABLE new_accounts AS
SELECT 'ACC-' || n AS account_id, gen_random_uuid() AS entry_id, gen_random_uuid() AS command_id
FROM generate_series(:start, :start + :pool - 1) AS n
WHERE NOT EXISTS (SELECT 1 FROM accounts a WHERE a.account_id = 'ACC-' || n);

INSERT INTO accounts (account_id, owner_ref, currency, type, status, posted_balance)
SELECT account_id, 'load-maker', 'INR', 'CUSTOMER', 'ACTIVE', :funding FROM new_accounts;

INSERT INTO journal_entries (entry_id, transfer_id, kind, description, posted_at, created_by, command_id)
SELECT entry_id, NULL, 'ADJUSTMENT', 'load-test funding', now(), 'loadtest-seed', command_id FROM new_accounts;

INSERT INTO postings (entry_id, account_id, direction, amount_minor, currency, seq)
SELECT entry_id, 'ACC-800000', 'DR', :funding, 'INR', 1 FROM new_accounts
UNION ALL
SELECT entry_id, account_id, 'CR', :funding, 'INR', 2 FROM new_accounts;

-- the suspense account paid for all of it (DR lowers a balance)
UPDATE accounts SET posted_balance = posted_balance - :funding * (SELECT count(*) FROM new_accounts)
WHERE account_id = 'ACC-800000';

SELECT count(*) AS accounts_seeded FROM new_accounts;
COMMIT;
