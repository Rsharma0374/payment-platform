# ADR-0002: Money as `long` minor units + ISO 4217; floating point banned

Status: accepted

## Context
Rounding errors in a ledger are silent, accumulate and are hard to find. Currencies have different minor-unit exponents
(INR 2, JPY 0, KWD 3).

## Decision
Amounts are `long` minor units (paise, cents) with an ISO 4217 currency code, everywhere: Java (`Money` record in `common`),
JSON (`minorUnits` + `currency`), Kafka payloads, and Postgres (`BIGINT amount_minor`, `CHAR(3) currency`). `float`,
`double`, `BigDecimal` for money, and JSON numbers with fractions are not used. `Money` uses `Math.*Exact`, so overflow
throws instead of wrapping. Maximum accepted amount is 999 999 999 999 999 minor units.

## Consequences
* Arithmetic is exact and cheap; sums in SQL are plain `SUM(bigint)`.
* Display formatting and currency exponents are a presentation concern at the edge; the platform never converts currencies.
* The rule is enforced by an ArchUnit test (`noFloatingPointInMoneyPackages`) over the money-handling packages, and by the
  `Money` unit tests including overflow.
* Cross-currency transfers are out of scope (ARCHITECTURE section 1).
