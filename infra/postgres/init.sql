-- One database and one least-privilege role per service (ARCHITECTURE.md section 12, ADR-0005).
-- DEV ONLY passwords. In prod, create roles with real secrets from the secrets manager (SECURITY.md A6/B6).

CREATE ROLE payments_svc LOGIN PASSWORD 'payments_dev' CONNECTION LIMIT 30 NOSUPERUSER NOCREATEDB NOCREATEROLE;
CREATE ROLE saga_svc     LOGIN PASSWORD 'saga_dev'     CONNECTION LIMIT 30 NOSUPERUSER NOCREATEDB NOCREATEROLE;
CREATE ROLE ledger_svc   LOGIN PASSWORD 'ledger_dev'   CONNECTION LIMIT 30 NOSUPERUSER NOCREATEDB NOCREATEROLE;
CREATE ROLE fraud_svc    LOGIN PASSWORD 'fraud_dev'    CONNECTION LIMIT 30 NOSUPERUSER NOCREATEDB NOCREATEROLE;
CREATE ROLE recon_svc    LOGIN PASSWORD 'recon_dev'    CONNECTION LIMIT 30 NOSUPERUSER NOCREATEDB NOCREATEROLE;

-- The ledger's runtime role must not own its tables: an owner can always re-grant itself UPDATE/DELETE, and
-- Postgres foreign-key checks run as the table owner with UPDATE-level locks. So a separate migration-owner
-- role owns the schema and runs Flyway, while ledger_svc receives only the grants in the ledger migrations
-- (INSERT/SELECT on journal_entries and postings). See ADR-0012.
CREATE ROLE ledger_owner LOGIN PASSWORD 'ledger_owner_dev' CONNECTION LIMIT 5 NOSUPERUSER NOCREATEDB NOCREATEROLE;

-- The same split for the other four databases (ADR-0018, SECURITY SEC-08): every audit_log is append-only for the runtime
-- role, which is only meaningful if that role does not own the table (an owner can always re-grant itself UPDATE/DELETE).
CREATE ROLE payments_owner LOGIN PASSWORD 'payments_owner_dev' CONNECTION LIMIT 5 NOSUPERUSER NOCREATEDB NOCREATEROLE;
CREATE ROLE saga_owner     LOGIN PASSWORD 'saga_owner_dev'     CONNECTION LIMIT 5 NOSUPERUSER NOCREATEDB NOCREATEROLE;
CREATE ROLE fraud_owner    LOGIN PASSWORD 'fraud_owner_dev'    CONNECTION LIMIT 5 NOSUPERUSER NOCREATEDB NOCREATEROLE;
CREATE ROLE recon_owner    LOGIN PASSWORD 'recon_owner_dev'    CONNECTION LIMIT 5 NOSUPERUSER NOCREATEDB NOCREATEROLE;

CREATE DATABASE payments_db OWNER payments_owner;
CREATE DATABASE saga_db     OWNER saga_owner;
CREATE DATABASE ledger_db   OWNER ledger_owner;
CREATE DATABASE fraud_db    OWNER fraud_owner;
CREATE DATABASE recon_db    OWNER recon_owner;

-- A service role may connect only to its own database.
REVOKE CONNECT ON DATABASE payments_db FROM PUBLIC;
REVOKE CONNECT ON DATABASE saga_db     FROM PUBLIC;
REVOKE CONNECT ON DATABASE ledger_db   FROM PUBLIC;
REVOKE CONNECT ON DATABASE fraud_db    FROM PUBLIC;
REVOKE CONNECT ON DATABASE recon_db    FROM PUBLIC;
GRANT CONNECT ON DATABASE ledger_db TO ledger_svc;
GRANT CONNECT ON DATABASE payments_db TO payments_svc;
GRANT CONNECT ON DATABASE saga_db TO saga_svc;
GRANT CONNECT ON DATABASE fraud_db TO fraud_svc;
GRANT CONNECT ON DATABASE recon_db TO recon_svc;
