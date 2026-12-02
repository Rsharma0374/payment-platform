# ADR-0016: Reconciliation design choices (Phase 6)

Status: accepted

## The ledger records `endToEndId` (a gap in the specification)
ARCHITECTURE section 11 matches on `endToEndId`, but the ledger's journal only knew `transfer_id`; the `endToEndId` lives
in payment-api. Matching by any other key would have been a guess. The orchestrator already receives `endToEndId` in
`TransferAccepted`, so it now adds it to the CaptureHold / CreditAccount / ReverseCapture commands, and the ledger
stores it on the journal entry (migration V3, optional on the command, strictly validated when present). Entries made
before this change keep NULL; the matcher surfaces them as `NO-E2E:<transferId>` breaks instead of hiding them.

## What counts as "settled" on the ledger side
The ledger read API (`GET /api/v1/ledger/settlement-postings`, OPS, cursor-paged by posting id) returns every posting on
SETTLEMENT-type accounts for the UTC day. A payment is settled when the in-flight account paid it out: the DR posting of
the `CREDIT` entry. The capture (CR) and a reversal (DR of `REVERSE_CAPTURE`) are not settlements, so a payment that was
captured and then reversed correctly appears on neither side. Only `SETTLED` rows of the file count; other statuses are
reported as `ignoredCount`. A payout the scheme only *rejected* is therefore `MISSING_IN_SETTLEMENT`.

## Outcomes
`MATCHED` is not stored; the four exceptions are `MISSING_IN_SETTLEMENT`, `MISSING_IN_LEDGER`, `AMOUNT_MISMATCH` (amount
or currency) and `DUPLICATE_IN_SETTLEMENT` (an endToEndId settled more than once, even if the amounts agree). A duplicate
is reported in addition to, not instead of, the match of its first row, so the payment itself still reconciles while the
double settlement is raised.

## Idempotent re-run of a date
`runs.business_date` is unique and `breaks` is unique per (run, endToEndId, type). Re-running a date reuses the run row:
a break that still stands is refreshed but keeps its status and resolution (a person's decision is never overwritten); a
break that no longer applies is auto-resolved by `system:recon` and reopened if it comes back; a re-run that fails
restores the earlier completed result and only notes the failure. A run is claimed with a RUNNING row (a second
request gets 409; a RUNNING row older than 15 minutes is taken over as crashed). The slow work happens outside any DB
transaction; results are written in one.

## Settlement file integrity (SECURITY A1)
* The manifest (`.sha256`) is required by default and checked in constant time; a malformed or mismatching manifest fails
  the run. Files above 50 MB are refused before being read.
* The CSV is sniffed (UTF-8 text, no control bytes) and parsed strictly; one bad line fails the file, since reconciling
  half a file would invent breaks.
* The file's checksum is stored on the run. A different file for an already-reconciled date is refused (replay / swap
  defence) unless OPS passes `acceptChangedFile=true`, which is recorded on the run.
* The CSV export neutralises cells beginning with `= + - @ TAB CR` (CSV injection): break text comes from files and people.

## The service account
Reconciliation obtains a token from UAM's service-account endpoint (`POST /auth-service/v1/auth/service-token` with
productName, username = service account id, password = its secret; see ADR-0020) as a dedicated account with
the OPS role and caches the token until a minute before it expires; a 401 from the ledger triggers one re-login. The
credentials come from `RECON_SERVICE_USERNAME` / `RECON_SERVICE_PASSWORD` and have no defaults: without them a run fails
with a clear message. (The login contract is taken from the README and exercised against a stub; it has not been run
against a live UAM.)

## Metrics and the alert
`recon_breaks_total{type}` counts breaks as first detected. The Grafana rule watches the gauge
`recon_open_breaks{type}` (breaks not yet RESOLVED) rather than the counter, so it keeps firing until OPS resolves every
break. A second rule fires on `recon_runs_total{status="FAILED"}`. Prometheus can only scrape `/actuator/prometheus`
once it is given a token; that wiring belongs to Phase 7.
