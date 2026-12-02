#!/usr/bin/env bash
# Starts every service as a background JVM; logs in logs/<service>.log, pids in .pids/.
# Usage: ./scripts/start-all.sh [profile]   (default: dev)
set -euo pipefail
source "$(dirname "${BASH_SOURCE[0]}")/_common.sh"

PROFILE="${1:-dev}"
JAVA_BIN="$(resolve_java)"
HEAP="${SERVICE_HEAP:--Xmx384m}"
mkdir -p "$PID_DIR" "$LOG_DIR"
cd "$ROOT"          # relative paths in config (e.g. ./infra/settlement) resolve from the repo root

if [ -f "$ROOT/.env" ]; then set -a; source "$ROOT/.env"; set +a; fi

if [ "${SKIP_BUILD:-0}" != 1 ]; then
  echo "Packaging (incremental, tests skipped; set SKIP_BUILD=1 to reuse existing jars)..."
  (cd "$ROOT" && JAVA_HOME="$(dirname "$(dirname "$JAVA_BIN")")" ./mvnw -q -DskipTests package)
fi

# Tracing: OTEL_ENABLED=1 attaches the OpenTelemetry agent; spans go to Jaeger (docker compose --profile tracing up -d jaeger)
# by default. Metrics and logs stay with Prometheus and the JSON log files, so those exporters are off.
AGENT=()
if [ "${OTEL_ENABLED:-0}" = 1 ]; then
  ensure_otel_agent
  AGENT=("-javaagent:$OTEL_AGENT_JAR")
  export OTEL_EXPORTER_OTLP_ENDPOINT="${OTEL_EXPORTER_OTLP_ENDPOINT:-http://localhost:14318}"
  export OTEL_EXPORTER_OTLP_PROTOCOL="${OTEL_EXPORTER_OTLP_PROTOCOL:-http/protobuf}"
  export OTEL_METRICS_EXPORTER=none OTEL_LOGS_EXPORTER=none
  export OTEL_TRACES_SAMPLER="${OTEL_TRACES_SAMPLER:-parentbased_traceidratio}"
  export OTEL_TRACES_SAMPLER_ARG="${OTEL_TRACES_SAMPLER_ARG:-1.0}"
  export OTEL_PROPAGATORS="tracecontext,baggage"
  echo "OpenTelemetry agent on; traces -> $OTEL_EXPORTER_OTLP_ENDPOINT (sampling $OTEL_TRACES_SAMPLER_ARG)"
fi

for s in "${SERVICES[@]}"; do
  if [ -f "$PID_DIR/$s.pid" ] && kill -0 "$(cat "$PID_DIR/$s.pid")" 2>/dev/null; then
    echo "$s already running (pid $(cat "$PID_DIR/$s.pid"))"; continue
  fi
  # shellcheck disable=SC2086
  OTEL_SERVICE_NAME="$s" nohup "$JAVA_BIN" $HEAP ${AGENT[@]+"${AGENT[@]}"} -jar "$ROOT/$s/target/$s.jar" --spring.profiles.active="$PROFILE" \
    >"$LOG_DIR/$s.log" 2>&1 &
  echo $! >"$PID_DIR/$s.pid"
  echo "started $s (pid $!, port $(port_of "$s"), profile $PROFILE)"
done

echo "Waiting for health..."
fail=0
for s in "${SERVICES[@]}"; do
  p="$(port_of "$s")"; mp="$(mgmt_port_of "$s")"; up=0
  for _ in $(seq 1 90); do
    if curl -fsS "http://localhost:$mp/actuator/health" 2>/dev/null | grep -q '"status":"UP"'; then up=1; break; fi
    sleep 1
  done
  if [ "$up" = 1 ]; then echo "  UP    $s :$p (management :$mp)"; else echo "  DOWN  $s :$p (see logs/$s.log)"; fail=1; fi
done
exit $fail
