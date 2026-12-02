# ADR-0010: Run on host processes / systemd first; containers and Kubernetes optional

Status: accepted

## Context
The platform is meant to be runnable by one engineer on a laptop or a single VM, and to be explainable end to end. A cluster
adds a large operational surface that the problem does not need.

## Decision
The primary deployment is five JVMs under systemd (`scripts/systemd/`), fronted by Kong/NGINX for `payment-api` only.
Infrastructure (Postgres, Kafka, Redis, Prometheus, Grafana, optional Jaeger) runs in Docker Compose for development.
Dockerfiles and Kubernetes manifests exist and follow the same configuration (environment variables, management port), but
the Kubernetes manifests are rendered, not run.

## Consequences
* Services bind `127.0.0.1` by default and expose actuator only on a loopback management port (ADR-0017); containers and
  pods override the bind address and rely on a NetworkPolicy.
* Secrets come from an `EnvironmentFile` with restrictive permissions or a secret manager; nothing secret is in the repository.
* Graceful shutdown is part of the contract: SIGTERM, a 30 s drain, exit 143 treated as success, `TimeoutStopSec=45`.
* A unit's structure is checked in CI (`scripts/systemd/check-units.sh`); the units themselves have not been exercised on a
  real systemd host from this repository's development machine (macOS).
