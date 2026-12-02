-- One-off upgrade for a Postgres volume created BEFORE the owner/runtime role split (ADR-0018, SEC-08).
-- A fresh volume gets the split from init.sql; an old one keeps init.sql's old state because init scripts run only once.
-- Idempotent. Run as the superuser:
--   docker exec -i -e PGPASSWORD=... payments-postgres psql -U postgres -v ON_ERROR_STOP=1 < infra/postgres/upgrade-to-owner-roles.sql
-- After it, start the services: Flyway (now running as the owner) applies the new migrations that create the audit logs
-- and revoke the runtime roles' rights to rewrite them. Nothing else about the data changes.
DO $$
DECLARE r text;
BEGIN
  FOREACH r IN ARRAY ARRAY['payments', 'saga', 'fraud', 'recon'] LOOP
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = r || '_owner') THEN
      EXECUTE format('CREATE ROLE %I LOGIN PASSWORD %L CONNECTION LIMIT 5 NOSUPERUSER NOCREATEDB NOCREATEROLE',
                     r || '_owner', r || '_owner_dev');
    END IF;
  END LOOP;
END $$;

\connect payments_db
REASSIGN OWNED BY payments_svc TO payments_owner;
\connect saga_db
REASSIGN OWNED BY saga_svc TO saga_owner;
\connect fraud_db
REASSIGN OWNED BY fraud_svc TO fraud_owner;
\connect recon_db
REASSIGN OWNED BY recon_svc TO recon_owner;

\connect postgres
GRANT CONNECT ON DATABASE payments_db TO payments_svc;
GRANT CONNECT ON DATABASE saga_db TO saga_svc;
GRANT CONNECT ON DATABASE fraud_db TO fraud_svc;
GRANT CONNECT ON DATABASE recon_db TO recon_svc;
