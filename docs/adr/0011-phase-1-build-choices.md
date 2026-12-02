# ADR-0011: Phase 1 build and runtime choices

Status: accepted

## Context
PROMPT.md asks for the simplest option that runs as plain JVM processes on one host where the
specification is ambiguous. These are the ambiguities hit while building the skeleton.

## Decisions
1. **Spring Boot 3.4.13, Java 21.** The prompt says 3.4.x; 3.4.13 is the latest patch. The build pins
   `release 21` and the scripts prefer a JDK 21 even when a newer JDK is the default (Lombok and the
   toolchain are validated on 21 only).
2. **Cross-cutting behaviour lives in `common` as Spring Boot auto-configuration** (security chain,
   Problem Details advice, correlation filter, outbox writer/relay, dedup helper). Services contain only
   their own code, so default-deny cannot be forgotten in one service. A service may override any bean.
3. **Outbox relay and dedup use `JdbcTemplate`, not JPA entities.** This keeps `common` free of shared
   entities (rule 1) and lets the same relay work against every service's own `outbox` table.
4. **`double`/`float` ban** is enforced on fields and return types in money-related packages
   (`money`, `journal`, `account`, `hold`, `transfer`, `saga`). Fraud scoring (Jaro-Winkler) legitimately
   uses `double` and is outside those packages. ArchUnit does not see primitive fields as dependencies,
   so the rule inspects field/return types; a negative test in `common` proves it fails on a violation.
5. **One DB role per service owns its database** in Phase 1 (five roles, as specified). *(Superseded for `ledger_db` by ADR-0012: the ledger needs a separate schema-owner role.)* Phase 2 revokes
   `UPDATE`/`DELETE` on the journal tables from the ledger role and proves it with a test; if that proves
   impractical for Flyway (owner can re-grant), Phase 2 will split migrator and application roles.
6. **OWASP dependency-check is in the `security` Maven profile** (`./mvnw verify -Psecurity`), not the
   default `verify`: it downloads the NVD and is slow and rate-limited. CI runs it with the profile.
   Checkstyle, PMD, SpotBugs (+find-sec-bugs), CycloneDX and JaCoCo run in the default `verify`.
7. **Host ports for Postgres/Redis default to 5433/6380** (`POSTGRES_PORT`, `REDIS_PORT`) so the stack
   coexists with other local Postgres/Redis instances. Container-internal ports are unchanged.
8. **Reconciliation has no outbox/Kafka producer** in Phase 1: ARCHITECTURE.md section 12 lists only
   `runs` and `breaks` for `recon_db`. `payments.outbox.enabled=false` for that service.
9. **Dev credentials** are fixed in `infra/postgres/init.sql` and as `${VAR:default}` in
   `application-dev.yml` only. `application-prod.yml` has no defaults and fails fast.
10. **Testcontainers 1.21.4** (not the Boot-managed 1.20.x) because Docker Engine 29 rejects older clients.

## Consequences
Phase 2 starts from a working skeleton: every service boots against real Postgres, applies Flyway V1,
denies by default, and relays outbox rows through real Kafka.
