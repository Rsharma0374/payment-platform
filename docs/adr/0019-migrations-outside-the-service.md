# ADR-0019: Schema migrations run in a separate one-shot process (SEC-15)

Status: accepted (amends ADR-0012 and ADR-0018 for production)

## Context
ADR-0018 gave every database a schema-owner role and a restricted runtime role, so the runtime connection cannot rewrite
the audit log or the ledger journal. But Flyway ran inside each service at startup, so the long-running process held the
owner credentials too (SEC-15): anyone who could read the service's environment could bypass the split.

## Decision
* **Production services never migrate.** `application-prod.yml` sets `spring.flyway.enabled: false` and no longer references
  `DB_MIGRATION_*`. They set `payments.schema.require-current: true`, so `SchemaVersionGuard` refuses to start a service
  whose schema has pending or failed migrations. It reads Flyway's history as the runtime role, which now has `SELECT` on
  `flyway_schema_history` and nothing else there.
* **The same jar migrates in its own process.** `--spring.profiles.active=prod,migrate` makes `main()` hand over to
  `SchemaMigration`: a context with only a DataSource and Flyway (no web server, Kafka, Redis, schedulers or JPA). It
  migrates as the owner and exits 0, or exits non-zero on any failure. `application-migrate.yml` is the only place the owner
  credentials are read. Reusing the service jar means the migrations that run are exactly the ones the code was built and
  tested with.
* **Deployment.** systemd: `payments-migrate@<svc>.service` (oneshot, its own `payments-migrate` user, `EnvironmentFile=/etc/payments/<svc>.migrate.env`
  owned by root with mode 0600, so the `payments` user running the services cannot read it, `Restart=no`). Jenkins runs it before restarting each
  service and stops the deployment if it fails. Kubernetes: one `Job` per service (`infra/k8s/migrate-jobs.yaml`) with its own
  `payments-<svc>-migrate` secret; the Deployments' secrets never contain the owner credentials.
* **Development is unchanged.** The `dev` profile still migrates in-process with the dev owner passwords, because the
  convenience of `start-all.sh` matters more than isolation on a laptop.

## Consequences
* Migrations run while the previous version is still serving, so they must stay backward compatible with it (expand, deploy,
  then contract in a later release). Forgetting to migrate cannot go unnoticed: the new version will not start.
* `check-units.sh` fails if a service unit mentions migration credentials or if the migration unit loses its one-shot / separate
  user / separate env file / no-restart properties.
* Verified by `SchemaMigrationIT` (fresh database: migration mode applies every migration as the owner, the runtime role ends up
  with only its grants, the guard passes afterwards and refuses an unmigrated schema, a wrong owner password fails) and by running
  each real jar in `prod,migrate` mode against the development databases with an environment holding nothing but `DB_URL` and the
  owner credentials (each exited 0 in about 2 s, and only Flyway started).
* Not exercised: the systemd units on a real host and the Kubernetes Jobs on a cluster (both are only structure-checked and rendered).
