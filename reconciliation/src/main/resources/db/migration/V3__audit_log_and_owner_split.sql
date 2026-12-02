-- SEC-08 (ADR-0018): a tamper-evident audit_log in this service's database, and a runtime role that cannot rewrite it.
-- Runs as the schema owner (recon_owner); the runtime role is the placeholder ${app_role} (recon_svc).

CREATE TABLE audit_log (
    id            BIGSERIAL PRIMARY KEY,
    actor         TEXT        NOT NULL,
    action        TEXT        NOT NULL,
    resource_type TEXT        NOT NULL,
    resource_id   TEXT        NOT NULL,
    occurred_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    client_ip     TEXT,
    correlation_id TEXT,
    before_state  JSONB,
    after_state   JSONB,
    prev_hash     CHAR(64)    NOT NULL,
    row_hash      CHAR(64)    NOT NULL
);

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
