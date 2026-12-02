#!/usr/bin/env python3
"""DEV ONLY stand-in for UAM, for manual testing on a laptop. Never deploy it.

Serves GET /jwks.json (the public half of a throwaway key in .dev-auth/) and answers
POST /auth-service/v1/auth/service-token exactly like UAM's service-account endpoint, for one dev account
(username recon-dev / password dev-secret, roles OPS + SERVICE_ACCOUNT). Binds 127.0.0.1 only.
Tokens for people are minted with `dev-auth.sh token <sub> <ROLE>...` instead of a login.
"""
import json, sys
from http.server import BaseHTTPRequestHandler, HTTPServer
sys.path.insert(0, sys.argv[1])
import mint  # noqa: E402  (scripts/dev-auth/mint.py)

STATE = sys.argv[2]
PORT = int(sys.argv[3])


class Handler(BaseHTTPRequestHandler):
    def do_GET(self):
        if self.path != "/jwks.json":
            self.send_error(404); return
        body = open(f"{STATE}/jwks.json", "rb").read()
        self.send_response(200); self.send_header("Content-Type", "application/json"); self.end_headers()
        self.wfile.write(body)

    def do_POST(self):
        if self.path != "/auth-service/v1/auth/service-token":
            self.send_error(404); return
        length = int(self.headers.get("Content-Length", 0))
        req = json.loads(self.rfile.read(length) or b"{}")
        if (req.get("productName"), req.get("username"), req.get("password")) != ("payments", "recon-dev", "dev-secret"):
            self.send_response(401); self.send_header("Content-Type", "application/json"); self.end_headers()
            self.wfile.write(b'{"error":"INVALID_CREDENTIALS","message":"Invalid credentials"}'); return
        token = mint.mint(STATE, "recon-dev", ["OPS", "SERVICE_ACCOUNT"], extra={"token_use": "service"})
        body = json.dumps({"accessToken": token, "tokenType": "Bearer", "expiresIn": 600}).encode()
        self.send_response(200); self.send_header("Content-Type", "application/json")
        self.send_header("Cache-Control", "no-store"); self.end_headers(); self.wfile.write(body)

    def log_message(self, *args):
        pass


HTTPServer(("127.0.0.1", PORT), Handler).serve_forever()
