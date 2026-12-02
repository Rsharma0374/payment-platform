#!/usr/bin/env python3
"""DEV ONLY: mint an RS256 access token shaped like UAM's (iss, sub, exp, product=payments, roles) with the throwaway key.

  python3 mint.py <state-dir> <subject> <ROLE> [ROLE ...]
"""
import base64, json, subprocess, sys, time

ISSUER = "https://uam.guardianservices.in"     # = UAM's dev issuer and the payments services' default PAYMENTS_ISSUER
KID = "dev-auth-1"


def b64(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode()


def mint(state, sub, roles, ttl=900, extra=None):
    now = int(time.time())
    header = b64(json.dumps({"alg": "RS256", "typ": "JWT", "kid": KID}).encode())
    claims = {"iss": ISSUER, "sub": sub, "iat": now, "exp": now + ttl, "product": "payments",
              "productName": "payments", "roles": roles}
    claims.update(extra or {})
    body = b64(json.dumps(claims).encode())
    signing_input = f"{header}.{body}".encode()
    sig = subprocess.run(["openssl", "dgst", "-sha256", "-sign", f"{state}/key.pem"], input=signing_input,
                         capture_output=True, check=True).stdout
    return f"{header}.{body}.{b64(sig)}"


if __name__ == "__main__":
    if len(sys.argv) < 4:
        sys.exit("usage: mint.py <state-dir> <subject> <ROLE> [ROLE ...]")
    print(mint(sys.argv[1], sys.argv[2], sys.argv[3:]))
