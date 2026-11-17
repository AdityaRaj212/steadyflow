#!/usr/bin/env bash
# M2 acceptance: take one event end to end through the running Compose stack.
#   1. the operator creates a tenant
#   2. the tenant registers an endpoint pointing at the test receiver
#   3. the tenant posts an event
#   4. the receiver logs a verified delivery
#   5. the delivery log shows the attempt
#
# Usage: export OPERATOR_KEY=<the key whose hash is in deploy/.env>; deploy/e2e-smoke.sh
# Needs curl and jq. Prints ids only, never API keys or signing secrets.
set -euo pipefail

API=${API:-http://127.0.0.1:8080}
RECEIVER=${RECEIVER:-http://127.0.0.1:9000}
# The address workers use to reach the receiver inside the Compose network.
RECEIVER_FROM_WORKERS=${RECEIVER_FROM_WORKERS:-http://receiver:9000}
TIMEOUT_SECONDS=${TIMEOUT_SECONDS:-30}
: "${OPERATOR_KEY:?export OPERATOR_KEY (the key whose SHA-256 is OPERATOR_KEY_HASH in deploy/.env)}"

step() { printf '\n== %s\n' "$*"; }
fail() { printf 'FAIL: %s\n' "$*" >&2; exit 1; }

run_id=$(date +%s)-$RANDOM

step "1. operator creates a tenant"
tenant=$(curl -fsS -X POST "$API/admin/v1/tenants" \
  -H "Authorization: Bearer $OPERATOR_KEY" -H 'Content-Type: application/json' \
  -d "{\"name\":\"smoke-$run_id\"}")
api_key=$(jq -r .api_key <<<"$tenant")
echo "tenant $(jq -r .tenant.id <<<"$tenant")"

step "2. tenant registers an endpoint at the test receiver"
name="smoke-$run_id"
endpoint=$(curl -fsS -X POST "$API/v1/endpoints" \
  -H "Authorization: Bearer $api_key" -H 'Content-Type: application/json' \
  -d "{\"url\":\"$RECEIVER_FROM_WORKERS/hooks/$name\",\"event_types\":[\"invoice.paid\"]}")
endpoint_id=$(jq -r .id <<<"$endpoint")
# Give the receiver the endpoint's signing secret, as a real receiver would store it.
jq -r .secret <<<"$endpoint" | curl -fsS -X PUT "$RECEIVER/_control/endpoints/$name/secret" --data-binary @-
echo "endpoint $endpoint_id -> $RECEIVER_FROM_WORKERS/hooks/$name"

step "3. tenant posts an event"
accepted=$(curl -fsS -X POST "$API/v1/events" \
  -H "Authorization: Bearer $api_key" -H 'Content-Type: application/json' \
  -H "Idempotency-Key: invoice-$run_id" -H 'Event-Type: invoice.paid' \
  -d "{\"invoice\":\"in_$run_id\",\"amount\":1200}")
event_id=$(jq -r .event_id <<<"$accepted")
echo "event $event_id accepted, deliveries: $(jq -r .deliveries <<<"$accepted")"

step "4. receiver logs a verified delivery"
deadline=$((SECONDS + TIMEOUT_SECONDS))
until record=$(curl -fsS "$RECEIVER/_control/records" \
        | jq -ce --arg id "$event_id" --arg ep "$name" \
            'map(select(.webhook_id == $id and .endpoint == $ep and .verified and .status == 200)) | first // empty'); do
  (( SECONDS < deadline )) || fail "no verified delivery of $event_id within ${TIMEOUT_SECONDS}s"
  sleep 0.5
done
echo "receiver: $record"

step "5. delivery log shows the attempt"
until delivery=$(curl -fsS "$API/v1/events/$event_id/deliveries" -H "Authorization: Bearer $api_key" \
        | jq -ce 'first | select(.status == "DELIVERED")'); do
  (( SECONDS < deadline )) || fail "delivery of $event_id did not reach DELIVERED within ${TIMEOUT_SECONDS}s"
  sleep 0.5
done
delivery_id=$(jq -r .id <<<"$delivery")
attempts=$(curl -fsS "$API/v1/deliveries/$delivery_id/attempts" -H "Authorization: Bearer $api_key")
echo "delivery $delivery_id: $(jq -c . <<<"$attempts")"
jq -e 'length >= 1 and (last | .http_status == 200 and .finished)' <<<"$attempts" >/dev/null \
  || fail "the last attempt is not a finished HTTP 200"

printf '\nPASS: event %s delivered, verified and logged\n' "$event_id"
