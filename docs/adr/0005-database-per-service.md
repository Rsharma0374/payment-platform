# ADR-0005: Database per service in one Postgres instance for dev / single VM

Status: accepted

## Context
Services must not share tables (a shared schema is a hidden, synchronous coupling), but a laptop or a single VM should not
need five database servers.

## Decision
One Postgres server, five logical databases (`payments_db`, `saga_db`, `ledger_db`, `fraud_db`, `recon_db`) and five roles,
each able to connect only to its own database (`REVOKE CONNECT ... FROM PUBLIC`; see `infra/postgres/init.sql`). Roles are
non-superuser with a connection limit. Flyway migrates each database independently.

## Consequences
* No cross-service SQL, joins or foreign keys; services exchange facts through Kafka or an API.
* The ledger splits runtime and migration roles (ADR-0012): the application role has `INSERT`/`SELECT` only on the journal.
* One server is one failure domain and one noisy neighbour; production should place the databases on separate servers or
  at least separate instances. Nothing in the code assumes they share a host.
* Test suites cap each context's connection pool, because a role's `CONNECTION LIMIT` is shared by every cached Spring
  context in a test JVM.
