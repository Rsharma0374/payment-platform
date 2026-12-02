-- SEC-08 (ADR-0018): the runtime role stops owning the schema and can no longer rewrite audit_log (created in V1).
-- Runs as the schema owner (payments_owner); the runtime role is the placeholder ${app_role} (payments_svc).

-- The runtime role does ordinary DML on the service's tables (it no longer owns them, so it can no longer ALTER, DROP,
-- TRUNCATE or GRANT), now and for tables later migrations create ...
GRANT USAGE ON SCHEMA public TO ${app_role};
GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO ${app_role};
GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA public TO ${app_role};
ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO ${app_role};
ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT USAGE, SELECT ON SEQUENCES TO ${app_role};
REVOKE ALL ON flyway_schema_history FROM ${app_role};

-- ... except the audit log, which is append-only: corrections are new rows, never edits. A later migration that adds
-- another append-only table must REVOKE the same way.
REVOKE UPDATE, DELETE, TRUNCATE ON audit_log FROM ${app_role};
