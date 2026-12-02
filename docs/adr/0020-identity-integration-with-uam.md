# ADR-0020: The contract with UAM, and service accounts for machine callers

Status: accepted (refines ADR-0006)

## Context
ADR-0006 delegated identity to UAM, but the integration had only ever been exercised against a stub (SEC-12). Reading UAM showed four
mismatches: UAM put the product in a `productName` claim while every payments service requires `product`; UAM had no `payments`
product or `MAKER` / `CHECKER` / `OPS` roles; UAM's login needs email, password and a CAPTCHA (and MFA for privileged roles), which a
batch job cannot do, while reconciliation called a non-existent `/auth-service/api/v1/auth/login` with a username; and UAM's
issuer differed from the payments default (and the dev one was misspelt).

## Decision
The changes live in UAM (branch `feature/payments-platform-support`, UAM migration V6) so that the payments services keep validating
ordinary RS256 tokens with no UAM-specific code:
* UAM tokens also carry `product` (same value as `productName`, which stays for existing clients).
* UAM has a `payments` product (10-minute tokens, audience `payments-platform`) and privileged roles `MAKER`, `CHECKER`, `OPS`
  (`ADMIN` existed). Privileged in UAM means: granted only by an administrator, never self-assigned at registration, MFA required
  to log in. That matters most for `MAKER`: a non-privileged role would let anyone register and move money.
* **Service accounts** for machine callers: a UAM super admin creates one (`POST /v1/admin/service-accounts`, roles never `ADMIN`)
  and receives a generated 256-bit secret once; the account exchanges id and secret at `POST /v1/auth/service-token` for a token
  with no session, marked `token_use=service`. UAM refuses such tokens on its own API, so a leaked reconciliation credential reaches
  only what its roles allow in the payments platform. Secrets can be rotated (`POST /v1/admin/service-accounts/{id}/secret`).
  The request uses the field names reconciliation already sent (`productName`, `username` = account id, `password` = secret), so
  the payments change is the URL: `RECON_UAM_LOGIN_URL` now defaults to `.../auth-service/v1/auth/service-token`.
* UAM's JWKS modulus is now unsigned as RFC 7518 requires (Nimbus tolerated the old leading zero byte; stricter libraries do not).
* UAM's dev issuer had a typo (`uam.gusrdianservices.in`); it is fixed in the UAM branch, and the payments default
  `PAYMENTS_ISSUER` is now that dev issuer, `https://uam.guardianservices.in`. In production it must be set to UAM's `JWT_ISSUER`.

## Consequences
* Verified on the UAM side: `JwtServicePaymentsContractTest` validates UAM-issued user and service tokens with Nimbus against UAM's own
  JWKS document and the payments claim rules; `ServiceAccountIntegrationTest` (4 cases, hermetic: real application, Testcontainers
  Postgres and Redis) covers creation by a super admin only, token issuance and its claims, generic 401s, secret rotation, and that a
  service token cannot call UAM's API. On the payments side reconciliation's tests now stub the real path. The two systems have not
  been run together end to end.
* UAM signs with a key it generates at startup: restarting UAM invalidates outstanding tokens (the payments services refetch the JWKS
  on an unknown `kid`, so new tokens work at once), and several UAM replicas would each sign with a different key. A managed signing key
  is UAM's to provide.
