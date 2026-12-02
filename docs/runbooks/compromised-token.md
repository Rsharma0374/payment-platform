# Runbook: compromised token or credential

Access tokens are RS256 JWTs, valid at most 15 minutes, validated locally against UAM's JWKS: **there is no
per-request revocation check**, so revoking a token at UAM takes effect when it expires. The levers below differ in speed.

## 1. Contain (minutes)
1. In UAM, disable the user or service account and revoke its sessions/refresh tokens, so no new access token is issued.
2. If the *signing key* may be exposed (not just one token): rotate it in UAM and remove the old `kid` from the JWKS. Services
   refetch the JWKS when they see an unknown `kid`; to force an immediate refresh restart the services
   (`systemctl restart payments-<svc>`). Tokens signed by the removed key stop validating.
3. If a **service account** (reconciliation -> ledger) leaked: rotate its password in UAM and in
   `/etc/payments/reconciliation.env` (`RECON_SERVICE_PASSWORD`), restart `payments-reconciliation`.
4. If an environment file or database password leaked: rotate it, restart the service, and treat the previous value as public.
   That includes `DB_MIGRATION_PASSWORD` (the schema-owner role that can rewrite audit tables; it lives only in
   `/etc/payments/<svc>.migrate.env` and the migration Job secret) and a service's Kafka credential:
   re-run `infra/kafka/secure-setup.sh` with the new password (it re-sets the SCRAM credential), update `KAFKA_PASSWORD` in the
   service's env file and restart it. A leaked Kafka credential lets its holder write that service's topics (see `infra/kafka/acls.csv`).

## 2. Scope the damage
Everything a token did is attributable by `sub`:
```bash
# every service keeps its own chain: check the one(s) the subject could reach, and none should report valid=false
for port in 10010 10011 10012 10013 10014; do curl -s -H "Authorization: Bearer $OPS_TOKEN" localhost:$port/api/v1/audit/verify; echo; done
```
```sql
-- payments_db: what did this subject do, and when
SELECT occurred_at, action, resource_type, resource_id, client_ip FROM audit_log WHERE actor = :sub ORDER BY occurred_at;
SELECT transfer_id, status, amount_minor, created_at FROM transfers WHERE maker_user_id = :sub ORDER BY created_at;
```
Also review approvals made by that subject, fraud rule / sanctions changes (`GET /api/v1/fraud/admin/changes`, ADMIN), manual
adjustments, DLQ replays (`payments.audit`, type `DlqReplayed`), and reconciliation break resolutions.

## 3. Reverse
Money moved by the attacker is reversed through the normal paths: failing transfers that are still in flight (reject at
approval, release fraud holds), and four-eyes adjustments for completed ones (see the duplicate-payment runbook, step 4).
Fraud-rule or sanctions changes made with the token are reverted through a new four-eyes change.

## 4. Verify and follow up
Trial balance balanced; no new activity from the subject; audit chain verified. Log it in SECURITY.md Part B (finding, fix,
verification), and check whether a log line contained the token (the redaction filter should have masked it; if not, add the
sample to `RedactorTest`).
