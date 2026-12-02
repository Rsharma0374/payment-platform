#!/usr/bin/env bash
# Creates the per-service SASL/SCRAM users and applies infra/kafka/acls.csv to a broker that already has SASL +
# the StandardAuthorizer enabled (SEC-10). Run it as a Kafka admin (a super user); it is idempotent.
#
#   KAFKA_BIN=/opt/kafka/bin BOOTSTRAP=broker:9092 ADMIN_CONFIG=./admin.properties \
#   PAYMENT_API_PASSWORD=... ORCHESTRATOR_PASSWORD=... LEDGER_PASSWORD=... FRAUD_PASSWORD=... \
#   ./infra/kafka/secure-setup.sh
#
# admin.properties holds the admin client's security.protocol / sasl.* settings. Passwords come from the environment so
# they never land in a file or in shell history; the same values go into each service's /etc/payments/<svc>.env as
# KAFKA_PASSWORD (KAFKA_USERNAME is the service name).
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
KAFKA_BIN="${KAFKA_BIN:?Set KAFKA_BIN to the directory holding kafka-configs.sh and kafka-acls.sh}"
BOOTSTRAP="${BOOTSTRAP:?Set BOOTSTRAP}"
ADMIN_CONFIG="${ADMIN_CONFIG:?Set ADMIN_CONFIG to the admin client properties file}"

user_password() {
  case "$1" in
    payment-api) echo "${PAYMENT_API_PASSWORD:?}";; orchestrator) echo "${ORCHESTRATOR_PASSWORD:?}";;
    ledger-service) echo "${LEDGER_PASSWORD:?}";; fraud-screening) echo "${FRAUD_PASSWORD:?}";;
  esac
}

for svc in payment-api orchestrator ledger-service fraud-screening; do
  "$KAFKA_BIN/kafka-configs.sh" --bootstrap-server "$BOOTSTRAP" --command-config "$ADMIN_CONFIG" --alter \
    --add-config "SCRAM-SHA-512=[password=$(user_password "$svc")]" --entity-type users --entity-name "$svc" </dev/null >/dev/null
  echo "user ok: $svc"
done

grep -vE '^\s*(#|$)' "$HERE/acls.csv" | while IFS=, read -r principal operation rtype rname pattern; do
  args=(--bootstrap-server "$BOOTSTRAP" --command-config "$ADMIN_CONFIG" --add --force
        --allow-principal "User:$principal" --operation "$operation" --resource-pattern-type "$pattern")
  case "$rtype" in
    TOPIC) args+=(--topic "$rname");;
    GROUP) args+=(--group "$rname");;
    *) echo "bad resource type in acls.csv: $rtype" >&2; exit 1;;
  esac
  # </dev/null: the loop reads the CSV from stdin, and nothing the command does may consume the remaining rows
  "$KAFKA_BIN/kafka-acls.sh" "${args[@]}" </dev/null >/dev/null
  echo "acl ok: $principal $operation $rtype $rname ($pattern)"
done
