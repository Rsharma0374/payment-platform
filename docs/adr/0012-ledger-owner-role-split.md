# ADR-0012: Separate schema-owner and runtime roles for the ledger database

Status: accepted (supersedes ADR-0011 decision 5 for `ledger_db`)

## Context
SECURITY.md A5 requires the application role to have no `UPDATE`/`DELETE` on `journal_entries` and `postings`.
ADR-0011 planned to revoke those from the single owning role. That fails in practice for two reasons, both
found while writing the grant test:

1. Postgres foreign-key checks (`postings.entry_id -> journal_entries`) lock the referenced row with
   `SELECT ... FOR KEY SHARE`, which needs `UPDATE` privilege. Revoking it from the owner breaks every insert
   into `postings`.
2. An owner can always `GRANT` itself the privilege back, so a revoke from the owner proves little.

## Decision
`ledger_db` is owned by a separate `ledger_owner` role that runs Flyway. The runtime role `ledger_svc`
(the app's datasource) is granted only what it needs by migration V2 (placeholder `${app_role}`):
`SELECT, INSERT` on `journal_entries` and `postings`; `SELECT, INSERT, UPDATE` on mutable tables.
FK checks run as the owner, so they keep working. The other four services keep one role per database since
they have no append-only tables.

## Consequences
* Dev/test use `spring.flyway.user=ledger_owner`; in prod the service does not migrate at all and the owner credentials
  (`DB_MIGRATION_USER`/`DB_MIGRATION_PASSWORD`) are given only to the one-shot migration process (ADR-0019).
* Every future ledger migration must `GRANT` its new tables to `${app_role}`; forgetting shows up as a
  permission error in the integration tests, not in production.
* Existing dev databases created by Phase 1 must be recreated (`ledger_db` only; it held no data).
* The tests run as the real non-superuser role against Postgres initialised from `infra/postgres/init.sql`,
  so the grants under test are the ones that ship.
