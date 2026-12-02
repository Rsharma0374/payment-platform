# Kubernetes manifests (optional)

The primary deployment target is plain JVMs under systemd (`scripts/systemd/`). These manifests exist for teams that run
on Kubernetes; they are **not exercised by CI** and have only been schema-checked.

- Probes use the **management port** (public port + 10000), which is not in any `Service`.
- `MANAGEMENT_ADDRESS=0.0.0.0` is required for the kubelet and Prometheus to reach it, so `network-policies.yaml` is not
  optional: it limits the management ports to the `monitoring` namespace.
- `terminationGracePeriodSeconds: 45` > Spring's 30 s graceful phase, so a rolling update drains the outbox.
- `fraud-screening` and `reconciliation` run one replica with `Recreate` (local Streams state / single scheduler).
- `kubectl kustomize infra/k8s` renders everything; create the `payments-<service>-env` secrets first (names: `scripts/systemd/env.example`,
  including the `KAFKA_*` SASL settings for the four services that use Kafka), and separately `payments-<service>-migrate`
  (`DB_URL`, `DB_MIGRATION_USER`, `DB_MIGRATION_PASSWORD`) for the migration Jobs in `migrate-jobs.yaml`. Run the Jobs and wait
  for them (`kubectl wait --for=condition=complete job/<svc>-migrate`) before rolling the Deployments; a Deployment started
  first crash-loops on its schema guard until the migration has run, which is the intended failure.
