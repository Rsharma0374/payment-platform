#!/usr/bin/env bash
# Graceful stop (SIGTERM; Spring's graceful shutdown gets up to 30 s), SIGKILL as a last resort.
set -uo pipefail
source "$(dirname "${BASH_SOURCE[0]}")/_common.sh"

for s in "${SERVICES[@]}"; do
  f="$PID_DIR/$s.pid"
  [ -f "$f" ] || { echo "$s: not started by start-all.sh"; continue; }
  pid="$(cat "$f")"
  if kill -0 "$pid" 2>/dev/null; then
    kill -TERM "$pid"
    for _ in $(seq 1 40); do kill -0 "$pid" 2>/dev/null || break; sleep 1; done
    if kill -0 "$pid" 2>/dev/null; then echo "$s: forcing kill"; kill -KILL "$pid"; else echo "stopped $s"; fi
  else
    echo "$s: not running"
  fi
  rm -f "$f"
done
