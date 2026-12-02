# System context

```mermaid
flowchart LR
  client([Maker / Checker / Ops client]) -->|HTTPS + JWT| kong[Kong / NGINX]
  kong -->|10010| api[payment-api]
  uam[(UAM: JWKS + login)] -. validates RS256 .-> api & orch & ledger & fraud & recon

  api -- payments_db --- pdb[(Postgres)]
  api <-->|idempotency cache| redis[(Redis)]

  api -->|payments.transfer.events| k{{Kafka}}
  k --> orch[orchestrator :10011]
  orch -->|payments.saga.commands.ledger| k
  orch -->|payments.saga.commands.fraud| k
  k --> ledger[ledger-service :10012]
  k --> fraud[fraud-screening :10013]
  ledger -->|payments.saga.replies| k
  fraud -->|payments.saga.replies| k
  k --> orch
  orch -->|payments.transfer.status| k
  k --> api

  fraud <-->|24h aggregates| redis
  fraud -. Kafka Streams velocity .- k

  recon[reconciliation :10014] -->|GET settlement-postings, service account| ledger
  files[(settlement CSV + checksum: fs or S3)] --> recon

  prom[Prometheus] -. scrapes loopback management ports 2001x .-> api & orch & ledger & fraud & recon
  prom --> graf[Grafana]
```

Each service owns one database (`payments_db`, `saga_db`, `ledger_db`, `fraud_db`, `recon_db`) and never reads another's.
Only `payment-api` is reachable from outside; everything else is internal. Actuator lives on a loopback-only management port.
