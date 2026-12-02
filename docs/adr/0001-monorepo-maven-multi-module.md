# ADR-0001: Monorepo with Maven multi-module; one deployable per module

Status: accepted

## Context
Five services share conventions (security, error model, outbox, event envelope, logging). Separate repositories would
force the shared code to be published and versioned before every change; one repository lets a contract change and all its
consumers land in one commit and one `verify`.

## Decision
One Git repository, one Maven reactor: `common` (a library) plus `payment-api`, `orchestrator`, `ledger-service`,
`fraud-screening`, `reconciliation`. Each service module builds its own executable jar and is deployed on its own.
`common` is a Spring Boot auto-configuration library: services get security, error handling, the outbox relay and
telemetry by depending on it, not by copy-paste.

## Consequences
* Services are independent at runtime (own database, own process, own port) but share a build and a version. A change to
  `common` rebuilds everything; that is deliberate, as it is how a broken contract is noticed.
* Independence is **enforced, not hoped for**: an ArchUnit test in every module fails if a service imports another
  service's packages (`ArchitectureRules.noOtherServicePackages`). Only `common` may be shared.
* Quality gates (Checkstyle, PMD, SpotBugs with find-sec-bugs, JaCoCo, CycloneDX) are configured once in the parent POM.
* If the services ever get separate owners, `common` becomes a published artifact and the modules can be split with
  `git filter-repo`; nothing in the code needs to change.
