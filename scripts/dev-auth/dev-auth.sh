#!/usr/bin/env bash
# DEV ONLY token issuer for manual testing without a running UAM (see scripts/dev-auth/dev_auth_server.py).
#   ./scripts/dev-auth/dev-auth.sh start                  # key in .dev-auth/ (git-ignored), JWKS on 127.0.0.1:18080
#   ./scripts/dev-auth/dev-auth.sh token maker1 MAKER     # prints a 15-minute token
#   ./scripts/dev-auth/dev-auth.sh stop
# Services then need PAYMENTS_JWKS_URI=http://127.0.0.1:18080/jwks.json (start-all prints the exports).
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
STATE="$ROOT/.dev-auth"
PORT="${DEV_AUTH_PORT:-18080}"

ensure_key() {
  mkdir -p "$STATE"; chmod 700 "$STATE"
  if [ ! -f "$STATE/key.pem" ]; then
    openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "$STATE/key.pem" 2>/dev/null
    chmod 600 "$STATE/key.pem"
  fi
  # JWKS from the public key: n and e as unsigned big-endian base64url (RFC 7518)
  python3 - "$STATE" <<'PY'
import base64, json, re, subprocess, sys
state = sys.argv[1]
text = subprocess.run(["openssl", "rsa", "-in", f"{state}/key.pem", "-noout", "-text"], capture_output=True, text=True).stdout
hexmod = "".join(re.search(r"modulus:\n((?:\s+[0-9a-f:]+\n)+)", text).group(1).split()).replace(":", "")
n = bytes.fromhex(hexmod).lstrip(b"\x00")
e = int(re.search(r"publicExponent: (\d+)", text).group(1)).to_bytes(3, "big").lstrip(b"\x00")
b64 = lambda b: base64.urlsafe_b64encode(b).rstrip(b"=").decode()
json.dump({"keys": [{"kty": "RSA", "use": "sig", "alg": "RS256", "kid": "dev-auth-1", "n": b64(n), "e": b64(e)}]},
          open(f"{state}/jwks.json", "w"))
PY
}

case "${1:-}" in
  start)
    ensure_key
    if [ -f "$STATE/server.pid" ] && kill -0 "$(cat "$STATE/server.pid")" 2>/dev/null; then
      echo "dev-auth already running (pid $(cat "$STATE/server.pid")) on 127.0.0.1:$PORT"; exit 0
    fi
    nohup python3 "$HERE/dev_auth_server.py" "$HERE" "$STATE" "$PORT" >"$STATE/server.log" 2>&1 &
    echo $! >"$STATE/server.pid"
    for _ in $(seq 1 20); do curl -fsS "http://127.0.0.1:$PORT/jwks.json" >/dev/null 2>&1 && break; sleep 0.25; done
    echo "dev-auth up on 127.0.0.1:$PORT (pid $(cat "$STATE/server.pid"))"
    ;;
  token)
    shift; [ $# -ge 2 ] || { echo "usage: dev-auth.sh token <subject> <ROLE> [ROLE...]" >&2; exit 2; }
    ensure_key >/dev/null
    python3 "$HERE/mint.py" "$STATE" "$@"
    ;;
  stop)
    if [ -f "$STATE/server.pid" ]; then kill "$(cat "$STATE/server.pid")" 2>/dev/null || true; rm -f "$STATE/server.pid"; fi
    echo "dev-auth stopped"
    ;;
  *) echo "usage: dev-auth.sh start|token <sub> <ROLE...>|stop" >&2; exit 2;;
esac
