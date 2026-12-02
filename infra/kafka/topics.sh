#!/usr/bin/env bash
# Creates every topic from ARCHITECTURE.md section 7.1 (idempotent) on the Redpanda broker started by infra/docker-compose.yml.
set -euo pipefail

CONTAINER="${REDPANDA_CONTAINER:-payments-redpanda}"
RPK="docker exec ${CONTAINER} rpk"

D7=604800000        # 7 days
D30=2592000000      # 30 days
D365=31536000000    # 365 days

# Same setting the Kafka broker had (KAFKA_AUTO_CREATE_TOPICS_ENABLE=false): only topics created here may exist.
$RPK cluster config set auto_create_topics_enabled false >/dev/null

create() { # name partitions retention_ms
  if ! $RPK topic describe "$1" >/dev/null 2>&1; then
    $RPK topic create "$1" --partitions "$2" --replicas 1 \
        --topic-config "retention.ms=$3" --topic-config cleanup.policy=delete >/dev/null
  fi
  echo "topic ok: $1 (partitions=$2)"
}

create payments.transfer.events        12 $D7
create payments.saga.commands.ledger   12 $D7
create payments.saga.commands.fraud    12 $D7
create payments.saga.replies           12 $D7
create payments.transfer.status        12 $D7
create payments.fraud.holdqueue         3 $D30
create payments.audit                   6 $D365

# Dead-letter topics: same partition count as the source, 30 days.
create payments.transfer.events.dlq        12 $D30
create payments.saga.commands.ledger.dlq   12 $D30
create payments.saga.commands.fraud.dlq    12 $D30
create payments.saga.replies.dlq           12 $D30
create payments.transfer.status.dlq        12 $D30
