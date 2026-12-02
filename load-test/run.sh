#!/usr/bin/env bash
# Seeds a pool of funded accounts, runs the Gatling TransferSimulation against a RUNNING platform and then checks the
# ledger invariants a second time with plain SQL, independently of the service under test.
#
#   LOADTEST_KEY=/path/to/private-key-pkcs8.pem ./load-test/run.sh [users] [duration-seconds]
#
# LOADTEST_KEY must be the private half of the key whose public JWKS the services trust (PAYMENTS_JWKS_URI).
# Dev only: the seed writes with the ledger_owner role, and the SQL checks use the compose Postgres admin.
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
source "$ROOT/scripts/_common.sh"

USERS="${1:-50}"
DURATION="${2:-60}"
POOL="${POOL:-5000}"
POOL_START="${POOL_START:-3000000}"
FUNDING="${FUNDING:-10000000}"          # 1,00,000.00 INR per account, in paise
PG_CONTAINER="${PG_CONTAINER:-payments-postgres}"
PG_ADMIN_PASSWORD="${POSTGRES_ADMIN_PASSWORD:-postgres_dev_admin}"
: "${LOADTEST_KEY:?Set LOADTEST_KEY to the PKCS#8 PEM private key the services trust}"

for s in "${SERVICES[@]}"; do
  [ "$s" = reconciliation ] && continue      # not on the transfer path
  curl -fsS "http://localhost:$(mgmt_port_of "$s")/actuator/health" | grep -q '"status":"UP"' \
    || { echo "$s is not UP; start the platform first (scripts/start-all.sh)"; exit 2; }
done

psql_in() { # database user password -- psql args...
  local db="$1" user="$2" pw="$3"; shift 3
  docker exec -i -e PGPASSWORD="$pw" "$PG_CONTAINER" psql -X -q -v ON_ERROR_STOP=1 -U "$user" -d "$db" "$@"
}
psql_admin() { psql_in "$1" postgres "$PG_ADMIN_PASSWORD" -At "${@:2}"; }

echo "== seeding $POOL accounts (ACC-$POOL_START ..)"
psql_in ledger_db ledger_owner "${LEDGER_OWNER_PASSWORD:-ledger_owner_dev}" -v pool="$POOL" -v start="$POOL_START" \
  -v funding="$FUNDING" <"$HERE/seed/seed-accounts.sql"

echo "== ledger before (SQL)"
LEDGER_SQL="SELECT (SELECT COALESCE(SUM(posted_balance),0) FROM accounts WHERE type='CUSTOMER') AS customer_total,
 (SELECT COALESCE(SUM(amount_minor) FILTER (WHERE direction='DR'),0) - COALESCE(SUM(amount_minor) FILTER (WHERE direction='CR'),0) FROM postings) AS dr_minus_cr,
 (SELECT COALESCE(SUM(amount_minor),0) FROM holds WHERE status='ACTIVE') AS active_holds,
 (SELECT COALESCE(SUM(held_balance),0) FROM accounts) AS held_balance,
 (SELECT COALESCE(posted_balance,0) FROM accounts WHERE account_id='ACC-900001') AS in_flight,
 (SELECT count(*) FROM accounts a LEFT JOIN (SELECT account_id, SUM(CASE direction WHEN 'CR' THEN amount_minor ELSE -amount_minor END) s FROM postings GROUP BY account_id) p
    ON p.account_id=a.account_id WHERE a.posted_balance <> COALESCE(p.s,0)) AS drifted_accounts"
BEFORE="$(psql_admin ledger_db -c "$LEDGER_SQL")"; echo "customer_total|dr_minus_cr|active_holds|held_balance|in_flight|drifted: $BEFORE"

echo "== gatling: $USERS concurrent users for ${DURATION}s"
RUN_START="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
rc=0
(cd "$HERE" && "$ROOT/mvnw" -q -B gatling:test -Dusers="$USERS" -Dduration="$DURATION" -Dpool="$POOL" \
  -DpoolStart="$POOL_START" -DprivateKey="$LOADTEST_KEY" ${EXTRA_GATLING_ARGS:-}) || rc=$?

echo "== independent checks (SQL)"
fail=0
AFTER="$(psql_admin ledger_db -c "$LEDGER_SQL")"; echo "customer_total|dr_minus_cr|active_holds|held_balance|in_flight|drifted: $AFTER"
if [ "$BEFORE" = "$AFTER" ]; then echo "  OK   customer money, holds, in-flight and drift unchanged"; else echo "  FAIL ledger changed: before=$BEFORE after=$AFTER"; fail=1; fi
IFS='|' read -r _ DRCR _ HELD _ DRIFT <<<"$AFTER"
[ "$DRCR" = 0 ] || { echo "  FAIL debits != credits ($DRCR)"; fail=1; }
[ "$DRIFT" = 0 ] || { echo "  FAIL $DRIFT accounts drifted"; fail=1; }

echo "  transfers created during the run, by final status:"
psql_admin payments_db -F ' ' -c "SELECT status, count(*) FROM transfers WHERE created_at >= '$RUN_START' GROUP BY 1 ORDER BY 2 DESC" | sed 's/^/    /'
NONTERMINAL="$(psql_admin payments_db -c "SELECT count(*) FROM transfers WHERE created_at >= '$RUN_START' AND status NOT IN ('COMPLETED','FAILED','REJECTED','EXPIRED')")"
[ "$NONTERMINAL" = 0 ] || { echo "  FAIL $NONTERMINAL transfers are not in a terminal state"; fail=1; }
ACTIVE="$(psql_admin saga_db -c "SELECT count(*) FROM sagas WHERE status IN ('RUNNING','PAUSED','COMPENSATING')")"
[ "$ACTIVE" = 0 ] || echo "  note $ACTIVE sagas still active (other traffic, or stuck: see the stuck-saga runbook)"

echo "== simulation's own ledger report"
cat "$HERE/target/ledger-invariants.txt" 2>/dev/null || { echo "  FAIL no invariants report was written"; fail=1; }
grep -q "LEDGER INVARIANTS HOLD" "$HERE/target/ledger-invariants.txt" 2>/dev/null || fail=1

if [ "$rc" != 0 ]; then echo "RESULT: FAIL (Gatling assertions failed, exit $rc)"; exit 1; fi
if [ "$fail" != 0 ]; then echo "RESULT: FAIL (ledger invariants)"; exit 1; fi
echo "RESULT: PASS"
