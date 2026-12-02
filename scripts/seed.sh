#!/usr/bin/env bash
# Seeds the ledger: one funding SUSPENSE account and 20 funded CUSTOMER accounts, through the public API.
# Funding uses the four-eyes adjustment flow, so TWO tokens for two different OPS users are required.
#
#   OPS_TOKEN=... OPS2_TOKEN=... ./scripts/seed.sh
#
# Fraud rules and the sanctions list are seeded in Phase 5 (fraud-screening admin API).
set -euo pipefail

: "${OPS_TOKEN:?Set OPS_TOKEN (JWT of an OPS user)}"
: "${OPS2_TOKEN:?Set OPS2_TOKEN (JWT of a different OPS user)}"
LEDGER="${LEDGER_URL:-http://localhost:10012}"
FUNDING_ACCOUNT="ACC-800000"
FUNDING_PER_ACCOUNT="${FUNDING_PER_ACCOUNT:-100000000}"   # 10,00,000.00 INR in paise

call() { # method path token [json]
  curl -sS -X "$1" "$LEDGER$2" -H "Authorization: Bearer $3" -H 'Content-Type: application/json' \
       ${4:+-d "$4"} -w '\n%{http_code}'
}
create_account() { # id owner type
  local out code
  out="$(call POST /api/v1/accounts "$OPS_TOKEN" \
    "{\"accountId\":\"$1\",\"ownerRef\":\"$2\",\"currency\":\"INR\",\"type\":\"$3\"}")"
  code="${out##*$'\n'}"
  case "$code" in 201) echo "created $1";; 409) echo "exists  $1";; *) echo "FAILED  $1 ($code): ${out%$'\n'*}"; exit 1;; esac
}

create_account "$FUNDING_ACCOUNT" "system:funding" SUSPENSE
for n in $(seq 1001 1020); do
  create_account "ACC-$n" "maker$(( (n - 1001) % 4 + 1 ))" CUSTOMER
done

for n in $(seq 1001 1020); do
  bal="$(call GET "/api/v1/accounts/ACC-$n/balance" "$OPS_TOKEN")"
  if [ "$(echo "${bal%$'\n'*}" | jq -r .postedMinor)" != "0" ]; then echo "funded  ACC-$n (skipped)"; continue; fi
  adj="$(call POST /api/v1/adjustments "$OPS_TOKEN" "{\"debitAccount\":\"$FUNDING_ACCOUNT\",\"creditAccount\":\"ACC-$n\",\"amountMinor\":$FUNDING_PER_ACCOUNT,\"currency\":\"INR\",\"reason\":\"dev seed funding\"}")"
  id="$(echo "${adj%$'\n'*}" | jq -r .adjustmentId)"
  call POST "/api/v1/adjustments/$id/approve" "$OPS2_TOKEN" >/dev/null
  echo "funded  ACC-$n"
done
echo "Ledger seeded."
