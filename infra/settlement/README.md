# Settlement files

Reconciliation matches the ledger against the scheme's settlement file for a business date (UTC day).

| File | Content |
|---|---|
| `settlement-YYYY-MM-DD.csv` | header `endToEndId,amountMinor,currency,status`, then one row per payment |
| `settlement-YYYY-MM-DD.csv.sha256` | the file's SHA-256 (`shasum -a 256 settlement-2026-11-13.csv > settlement-2026-11-13.csv.sha256`) |

Rules (enforced by `SettlementCsvParser` / `SettlementIntegrity`):

* UTF-8 text only, no control bytes; the header must be exact; **any bad line fails the whole file**.
* `endToEndId` `[A-Za-z0-9._/-]{1,35}`, `amountMinor` a positive integer (minor units, no decimals), `currency` ISO 4217
  upper case, `status` an upper-case word. No quoting. Only `SETTLED` rows are settlements; other statuses are counted
  as ignored.
* The manifest is **required** (`payments.recon.settlement.require-checksum`, default true) and must match; a file is
  never read without being verified. Maximum 50 MB.
* One file per date. Once a date is reconciled, a file with a *different* checksum is refused unless OPS re-runs the date
  with `acceptChangedFile=true` (recorded on the run).

Set `payments.recon.settlement.source=s3` (bucket `RECON_S3_BUCKET`, LocalStack via `RECON_S3_ENDPOINT`) to read the same
two objects from S3 instead of this directory.
