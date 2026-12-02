-- SEC-15 (ADR-0019): the service no longer migrates; at startup it checks, as the runtime role, that no migration is
-- pending (SchemaVersionGuard). That needs read access to Flyway's history and nothing more.
GRANT SELECT ON flyway_schema_history TO ${app_role};
