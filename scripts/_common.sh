#!/usr/bin/env bash
# Shared helpers for start-all.sh / stop-all.sh.
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PID_DIR="$ROOT/.pids"
LOG_DIR="$ROOT/logs"

# Order matters only for the demo: ledger and fraud first, then orchestrator, then API.
SERVICES=(ledger-service fraud-screening orchestrator payment-api reconciliation)

port_of() {
  case "$1" in
    payment-api) echo 10010;; orchestrator) echo 10011;; ledger-service) echo 10012;;
    fraud-screening) echo 10013;; reconciliation) echo 10014;;
  esac
}

# Actuator (health, metrics) is served on a loopback-only management port, public port + 10000 (SECURITY A3/A8).
mgmt_port_of() { echo $(( $(port_of "$1") + 10000 )); }

# The platform targets Java 21; prefer it even if a newer JDK is the default.
resolve_java() {
  if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/java" ]; then echo "$JAVA_HOME/bin/java"; return; fi
  if command -v /usr/libexec/java_home >/dev/null 2>&1; then
    local h; h="$(/usr/libexec/java_home -v 21 2>/dev/null || true)"
    if [ -n "$h" ]; then echo "$h/bin/java"; return; fi
  fi
  command -v java
}

# ---- OpenTelemetry Java agent (optional: OTEL_ENABLED=1 ./scripts/start-all.sh) -------------------------------------
OTEL_AGENT_VERSION="2.10.0"
OTEL_AGENT_SHA256="d05f6e36fac8db629263a6aaec2841cc934d064d7b19bfe38425b604b8b54926"
OTEL_AGENT_JAR="$ROOT/.otel/opentelemetry-javaagent.jar"

sha256_of() { if command -v sha256sum >/dev/null 2>&1; then sha256sum "$1" | cut -d' ' -f1; else shasum -a 256 "$1" | cut -d' ' -f1; fi; }

# Downloads the pinned agent from Maven Central and refuses to use a jar whose SHA-256 differs (supply chain, SECURITY A9).
ensure_otel_agent() {
  if [ -f "$OTEL_AGENT_JAR" ] && [ "$(sha256_of "$OTEL_AGENT_JAR")" = "$OTEL_AGENT_SHA256" ]; then return 0; fi
  mkdir -p "$(dirname "$OTEL_AGENT_JAR")"
  curl -fsSL -o "$OTEL_AGENT_JAR" \
    "https://repo1.maven.org/maven2/io/opentelemetry/javaagent/opentelemetry-javaagent/$OTEL_AGENT_VERSION/opentelemetry-javaagent-$OTEL_AGENT_VERSION.jar"
  if [ "$(sha256_of "$OTEL_AGENT_JAR")" != "$OTEL_AGENT_SHA256" ]; then
    rm -f "$OTEL_AGENT_JAR"; echo "OpenTelemetry agent checksum mismatch; not using it" >&2; return 1
  fi
}
