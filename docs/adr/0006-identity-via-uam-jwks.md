# ADR-0006: Delegate identity to UAM via JWKS; no local user store

Status: accepted

## Context
UAM (the sibling User Access Management service) already authenticates people and issues signed tokens. Duplicating users,
passwords or sessions in the payments platform would add attack surface for no benefit.

## Decision
Every service is an OAuth2 resource server validating RS256 JWTs locally against UAM's JWKS (cached, refreshed on an unknown
`kid`). A token is accepted only if it has the configured `iss`, `exp`, `sub`, `product = payments` and a `roles` claim
(MAKER, CHECKER, OPS, ADMIN). There is no per-request introspection call and no user table. Tokens are read from the
`Authorization` header only. Roles become authorities through a converter in `common`; `@PreAuthorize` guards every controller
method and the filter chain ends in `anyRequest().authenticated()`.

## Consequences
* A UAM outage does not stop token validation; revocation is bounded by token lifetime (<= 15 min), which is why the
  compromised-token runbook rotates keys as well as revoking sessions.
* Ownership checks use `sub` and a stable `owner_ref`, never a display name (maker != checker is on `sub`).
* The reconciliation service logs in as a real UAM service account with the OPS role; its credentials have no default.
  That login contract was exercised only against a stub in development and must be confirmed against real UAM.
* Tests mint tokens with a generated key and serve the JWKS from a stub.
