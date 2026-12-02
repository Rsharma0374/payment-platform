#!/usr/bin/env bash
# Structure check for the systemd units (CI-friendly: needs no systemd). Fails if a unit loses a property the
# platform relies on: clean SIGTERM handling, restart policy, secrets from an env file, and the hardening set.
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
fail=0
need() { # file pattern description
  grep -Eq "$2" "$1" || { echo "FAIL $(basename "$1"): $3"; fail=1; }
}
for svc in payment-api orchestrator ledger-service fraud-screening reconciliation; do
  f="$HERE/payments-$svc.service"
  [ -f "$f" ] || { echo "FAIL missing $f"; fail=1; continue; }
  need "$f" "^User=payments$" "must run as the unprivileged payments user"
  need "$f" "^EnvironmentFile=/etc/payments/$svc\.env$" "secrets must come from /etc/payments/$svc.env"
  need "$f" "^ExecStart=.*-jar /opt/payments/$svc/$svc\.jar .*--spring\.profiles\.active=prod" "must start the prod profile"
  need "$f" "^SuccessExitStatus=143$" "SIGTERM exit (143) must count as a clean stop"
  need "$f" "^Restart=always$" "must restart on crash"
  need "$f" "^KillSignal=SIGTERM$" "must stop with SIGTERM so graceful shutdown runs"
  for d in NoNewPrivileges=true ProtectSystem=strict ProtectHome=true PrivateTmp=true CapabilityBoundingSet= RestrictAddressFamilies; do
    need "$f" "^$d" "hardening directive $d missing"
  done
  # TimeoutStopSec must exceed the 30 s Spring shutdown phase, or systemd would SIGKILL mid-drain
  t="$(sed -n 's/^TimeoutStopSec=\([0-9]*\)$/\1/p' "$f")"
  if [ -z "$t" ] || [ "$t" -le 30 ]; then echo "FAIL $(basename "$f"): TimeoutStopSec must be > 30 (was '${t:-unset}')"; fail=1; fi
  # the management port must be the public port + 10000 and never be exposed
  mp="$(sed -n 's/^Environment=MANAGEMENT_PORT=\([0-9]*\)$/\1/p' "$f")"
  [ -n "$mp" ] && [ "$mp" -ge 20000 ] || { echo "FAIL $(basename "$f"): MANAGEMENT_PORT must be set to a 2xxxx port"; fail=1; }
  if grep -Eq "password|secret|token" "$f"; then echo "FAIL $(basename "$f"): contains something that looks like a secret"; fail=1; fi
done
# SEC-15: the services never see the owner credentials; only the one-shot migration unit does
for svc in payment-api orchestrator ledger-service fraud-screening reconciliation; do
  f="$HERE/payments-$svc.service"
  if grep -Eq "migrate|DB_MIGRATION" "$f"; then echo "FAIL $(basename "$f"): must not reference migration credentials"; fail=1; fi
done
m="$HERE/payments-migrate@.service"
if [ -f "$m" ]; then
  need "$m" "^Type=oneshot$" "migration must be a one-shot"
  need "$m" "^User=payments-migrate$" "migration must run as its own user, not the services' user"
  need "$m" "^EnvironmentFile=/etc/payments/%i\.migrate\.env$" "owner credentials must come from the separate migrate env file"
  need "$m" "^ExecStart=.*--spring\.profiles\.active=prod,migrate$" "must start the prod,migrate profiles"
  need "$m" "^Restart=no$" "a failed migration must not be retried automatically"
  for d in NoNewPrivileges=true ProtectSystem=strict CapabilityBoundingSet=; do need "$m" "^$d" "hardening directive $d missing"; done
else
  echo "FAIL missing $m"; fail=1
fi

if command -v systemd-analyze >/dev/null 2>&1; then
  systemd-analyze verify "$HERE"/payments-*.service || fail=1
else
  echo "(systemd-analyze not available here; structural checks only)"
fi
[ "$fail" = 0 ] && echo "systemd units OK"
exit "$fail"
