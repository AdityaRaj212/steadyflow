#!/usr/bin/env bash
# M3 walkthrough: makes each engine-reliability behaviour happen on the Compose stack, shows the evidence,
# and checks it. Run deploy/demo/watch.sh in a second terminal to watch the database while it runs.
#
# Usage: deploy/demo/m3.sh [scenario ...]        (no scenario: all of them, then restore)
#   retry      S-4   a receiver that always fails: jittered backoff between attempts, then the dead-letter queue
#   requeue    F-5   requeue that dead-lettered delivery once the receiver is fixed (ADR 0022)
#   heartbeat        a step that runs longer than the lease keeps it (heartbeats), then hits the execution timeout
#   crash      S-1   SIGKILL the worker running a step: another worker takes it over once the lease expires
#   zombie     S-2   freeze the worker running a step past its lease: its late result is discarded
#   shutdown   S-6   stop the worker running a step: the step is handed back at once and not counted
#   exhausted  S-11  kill the worker on every attempt: the step is dead-lettered without running again
#   outage     S-7   stop PostgreSQL: the API answers 503, workers keep running and recover afterwards
#   restore          put the workers back on application.yaml's timings
#
# Needs the stack from deploy/docker-compose.yml, curl and jq, and OPERATOR_KEY exported (the key whose
# SHA-256 is OPERATOR_KEY_HASH in deploy/.env). PAUSE=0 runs straight through without waiting for Enter.
# Scenarios run the workers with deploy/demo/m3.override.yml's short timings until "restore".
# Each run creates tenants named m3demo-<run>. Prints ids only, never API keys or signing secrets.
set -euo pipefail

cd "$(dirname "$0")/.."   # deploy/
API=${API:-http://127.0.0.1:8080}
RECEIVER=${RECEIVER:-http://127.0.0.1:9000}
PAUSE=${PAUSE:-1}
: "${OPERATOR_KEY:?export OPERATOR_KEY (the key whose SHA-256 is OPERATOR_KEY_HASH in deploy/.env)}"
for tool in curl jq docker; do
  command -v "$tool" >/dev/null || { echo "needs $tool on the PATH" >&2; exit 1; }
done

if [[ -t 1 ]]; then
  b=$'\033[1m' dim=$'\033[2m' green=$'\033[32m' red=$'\033[31m' off=$'\033[0m'
else
  b='' dim='' green='' red='' off=''
fi
passes=0 failures=0
tmp=$(mktemp -d)
# If a scenario fails or is interrupted midway, don't leave a worker frozen or PostgreSQL stopped.
on_exit() {
  local rc=$?
  rm -rf "$tmp"
  if (( rc != 0 )) && [[ -n ${run:-} ]]; then
    local c
    for c in $(docker ps -q --filter label=com.docker.compose.project=steadyflow --filter status=paused); do
      docker unpause "$c" >/dev/null || true
    done
    dc up -d >/dev/null 2>&1 || true
  fi
}
trap on_exit EXIT

# ---------------------------------------------------------------- output

banner() { printf '\n%s=== %s%s\n' "$b" "$*" "$off"; }
say()    { printf '%s\n' "$*" | fold -s -w 104 | sed 's/^/  /'; }
watch()  { printf '%s\n' "$*" | fold -s -w 100 | sed "s/^/  ${dim}watch |${off} /"; }
act()    { printf '  %s->%s %s\n' "$b" "$off" "$*"; }
indent() { sed 's/^/       /'; }
ok()     { printf '  %sPASS%s %s\n' "$green" "$off" "$*"; passes=$((passes + 1)); }
bad()    { printf '  %sFAIL%s %s\n' "$red" "$off" "$*"; failures=$((failures + 1)); }
die()    { bad "$*"; summary; exit 1; }

expect() {  # description actual expected
  if [[ $2 == "$3" ]]; then ok "$1"; else bad "$1: expected '$3', got '$2'"; fi
}
expect_that() {  # description command...
  local what=$1; shift
  if "$@"; then ok "$what"; else bad "$what"; fi
}
pause_for() {
  [[ $PAUSE == 1 ]] || return 0
  read -r -p "  ${dim}press Enter to $*${off} " _ </dev/tty
}
wait_for() {  # description seconds command...
  local what=$1 limit=$2; shift 2
  local deadline=$((SECONDS + limit))
  until "$@"; do
    (( SECONDS < deadline )) || die "$what did not happen within ${limit}s"
    sleep 0.3
  done
}
summary() {
  printf '\n%s%d passed, %d failed%s\n' "$b" "$passes" "$failures" "$off"
}

# ---------------------------------------------------------------- stack, database, API

dc()    { docker compose -f docker-compose.yml -f demo/m3.override.yml "$@"; }
sql()   { dc exec -T postgres psql -U steadyflow -d steadyflow -X -qtA -F ' ' -c "$1"; }
table() { dc exec -T postgres psql -U steadyflow -d steadyflow -X -q -P footer=off -P null=- -c "$1" | indent; }

# call METHOD PATH KEY [BODY [HEADER...]]: sets CODE and BODY. Never echo BODY from an endpoint create.
call() {
  local method=$1 path=$2 key=$3 body=${4:-}
  local args=(-sS -o "$tmp/body" -w '%{http_code}' --max-time 30 -X "$method" "$API$path"
              -H "Authorization: Bearer $key")
  [[ -z $body ]] || args+=(-H 'Content-Type: application/json' --data-binary "$body")
  local header
  for header in "${@:5}"; do args+=(-H "$header"); done
  CODE=$(curl "${args[@]}" 2>/dev/null) || CODE=000
  BODY=$(cat "$tmp/body" 2>/dev/null || true)
}

healthy()      { [[ $(docker inspect -f '{{if .State.Health}}{{.State.Health.Status}}{{end}}' "$1" 2>/dev/null) == healthy ]]; }
wait_healthy() { wait_for "$1 becoming healthy" 120 healthy "$1"; }
# A worker's id is "<hostname>-<random hex>", and a container's hostname is its short container id.
container_of() { docker inspect -f '{{.Name}}' "${1%-*}" | sed 's#^/##'; }

new_tenant() {  # name -> prints the tenant's API key
  call POST /admin/v1/tenants "$OPERATOR_KEY" "{\"name\":\"$1\"}"
  [[ $CODE == 201 ]] || die "creating tenant $1: HTTP $CODE (is OPERATOR_KEY the key whose hash is in deploy/.env?)"
  jq -r .api_key <<<"$BODY"
}

new_endpoint() {  # scenario -> EP (the receiver's name for it) and EP_TYPE (the only event type it receives)
  EP="$1-$run"
  # One event type per scenario: an endpoint subscribed to "*" would also get every other scenario's events.
  EP_TYPE="demo.$1"
  call POST /v1/endpoints "$TENANT_KEY" "{\"url\":\"http://receiver:9000/hooks/$EP\",\"event_types\":[\"$EP_TYPE\"]}"
  [[ $CODE == 2* ]] || die "creating endpoint $EP: HTTP $CODE"
  EP_ID=$(jq -r .id <<<"$BODY")
  # The receiver verifies signatures, so it needs the signing secret, as a real receiver would store it.
  jq -r .secret <<<"$BODY" | curl -fsS -X PUT "$RECEIVER/_control/endpoints/$EP/secret" --data-binary @-
}

receiver_mode() {  # ok | fail | hang (hang answers after 2 minutes)
  curl -fsS -X PUT "$RECEIVER/_control/endpoints/$EP/mode" --data-binary "$1"
  act "receiver endpoint $EP now answers: $1"
}

send_event() {  # -> EVENT DELIVERY WF
  call POST /v1/events "$TENANT_KEY" "{\"scenario\":\"$EP\"}" "Idempotency-Key: ${1:-$EP}" "Event-Type: $EP_TYPE"
  [[ $CODE == 2* ]] || die "posting an event: HTTP $CODE $BODY"
  EVENT=$(jq -r .event_id <<<"$BODY")
  call GET "/v1/events/$EVENT/deliveries" "$TENANT_KEY"
  [[ $(jq length <<<"$BODY") == 1 ]] || die "expected one delivery for event $EVENT, got $(jq length <<<"$BODY")"
  DELIVERY=$(jq -r --arg ep "$EP_ID" '.[] | select(.endpoint_id == $ep) | .id' <<<"$BODY")
  [[ -n $DELIVERY ]] || die "event $EVENT has no delivery to endpoint $EP"
  WF=$(sql "SELECT workflow_id FROM webhook.delivery WHERE id = '$DELIVERY'")
  act "event ${EVENT:0:8}.. -> delivery ${DELIVERY:0:8}.. -> engine workflow ${WF:0:8}.."
}

delivery_status() { call GET "/v1/deliveries/$DELIVERY" "$TENANT_KEY"; jq -r .status <<<"$BODY"; }
status_is()       { [[ $(delivery_status) == "$1" ]]; }
# The tenant's delivery log, compactly: "<attempt_no>:<http status | error | unfinished>" per row.
delivery_log() {
  call GET "/v1/deliveries/$DELIVERY/attempts" "$TENANT_KEY"
  jq -r '[.[] | "\(.attempt_no):\(if .finished then (.http_status // "error" | tostring) else "unfinished" end)"] | join(" ")' <<<"$BODY"
}
# The engine's attempt history, compactly: "<attempt>:<outcome, or - if none was recorded>".
engine_attempts() {
  sql "SELECT coalesce(string_agg(attempt || ':' || coalesce(outcome, '-'), ' ' ORDER BY attempt), '')
       FROM engine.step_attempt WHERE workflow_id = '$WF'"
}
engine_run()   { sql "SELECT status FROM engine.workflow_run WHERE id = '$WF'"; }
step_error()   { sql "SELECT coalesce(last_error, '') FROM engine.step_run WHERE workflow_id = '$WF'"; }
task_count()   { sql "SELECT count(*) FROM engine.task WHERE workflow_id = '$WF'"; }
task_owner()   { sql "SELECT coalesce(lease_owner, '') FROM engine.task WHERE workflow_id = '$WF'"; }
lease_left()   { sql "SELECT to_char(extract(epoch FROM run_at - now()), 'FM990.0') FROM engine.task WHERE workflow_id = '$WF'"; }
attempt_ran()  { [[ $(sql "SELECT count(*) FROM engine.step_attempt WHERE workflow_id = '$WF' AND attempt = $1") == 1 ]]; }
outcome_of()   { sql "SELECT coalesce(outcome, '') FROM engine.step_attempt WHERE workflow_id = '$WF' AND attempt = $1"; }
outcome_is()   { [[ $(outcome_of "$1") == "$2" ]]; }
worker_of()    { sql "SELECT worker_id FROM engine.step_attempt WHERE workflow_id = '$WF' AND attempt = $1"; }

request_sent() { [[ $(sql "SELECT count(*) FROM webhook.delivery_attempt WHERE delivery_id = '$DELIVERY' AND attempt_no = $1") -ge 1 ]]; }

wait_running() {  # attempt -> OWNER CONTAINER
  wait_for "attempt $1 starting" 40 attempt_ran "$1"
  # The step writes its delivery_attempt row just before the POST. Give the request a moment to reach the
  # receiver, so switching the receiver's mode afterwards can't change how this attempt is answered.
  wait_for "attempt $1 sending its request" 10 request_sent "$1"
  sleep 1
  OWNER=$(worker_of "$1")
  CONTAINER=$(container_of "$OWNER")
  act "attempt $1 is running on $CONTAINER (worker $OWNER)"
}

# ---------------------------------------------------------------- setup

setup() {
  [[ -z ${run:-} ]] || return 0
  banner "Setup: demo timings and a fresh tenant"
  say "Starting the stack with deploy/demo/m3.override.yml: lease 9s (so heartbeats every 3s), step timeout 15s, \
HTTP timeout 30s, 3 attempts with backoff ceilings 1s then 2s, shutdown grace 5s. This recreates the two \
worker containers if they were on other settings."
  dc up -d --wait >"$tmp/up.log" 2>&1 || { cat "$tmp/up.log"; die "docker compose up failed"; }
  local w
  for w in steadyflow-worker-1 steadyflow-worker-2; do
    docker inspect -f '{{range .Config.Env}}{{println .}}{{end}}' "$w" | grep -qx 'STEADYFLOW_ENGINE_LEASEDURATION=9s' \
      || die "$w is not running with the demo timings"
  done
  run=$(date +%Y%m%d-%H%M%S)
  TENANT_KEY=$(new_tenant "m3demo-$run")
  act "tenant m3demo-$run created; workers on demo timings"
  watch "deploy/demo/watch.sh shows this run's deliveries (and earlier demo runs') as rows change."
}

# ---------------------------------------------------------------- scenarios

s_retry() {
  setup
  banner "retry (S-4): jittered backoff, then the dead-letter queue"
  say "The receiver answers 500 to everything. Each failure schedules the next attempt after a random delay \
in [0, min(cap, base x 2^(n-1))] (full jitter, ADR 0005): ceiling 1s after attempt 1, 2s after attempt 2. \
After 3 attempts the workflow is dead-lettered. A reschedule also bumps lease_token, so the worker that \
just failed can't write to the task again."
  watch "engine.task flips between LEASED and 'backing off, due in Xs', and token grows on every claim and \
reschedule. step_attempt fills with RETRY rows; waited_before is the real gap (backoff + poll latency). \
The task row disappears when the workflow is dead-lettered."
  pause_for "run it"
  new_endpoint retry
  receiver_mode fail
  send_event
  wait_for "dead-lettering" 60 status_is DEAD_LETTERED
  RETRY_DELIVERY=$DELIVERY RETRY_WF=$WF RETRY_EP=$EP

  say "Engine attempts (waited_before includes up to 2s of idle polling on top of the backoff):"
  table "SELECT attempt, worker_id, outcome, error,
                round(extract(epoch FROM started_at - lag(finished_at) OVER (ORDER BY attempt))::numeric, 2) AS waited_before_s
         FROM engine.step_attempt WHERE workflow_id = '$WF' ORDER BY attempt"
  say "The delays the backoff actually drew, from the worker logs, against their ceilings:"
  local line n delay ceiling all_within=true
  dc logs --no-log-prefix worker 2>/dev/null | grep "step retry scheduled: workflow=$WF" \
    | sed -E 's/.* attempt=([0-9]+) .* delay=PT([0-9.]+)S .*/\1 \2/' >"$tmp/delays" || true
  while read -r n delay; do
    ceiling=$(( 1 << (n - 1) )); (( ceiling > 4 )) && ceiling=4
    printf '       after attempt %s: delay %ss, ceiling %ss\n' "$n" "$delay" "$ceiling"
    awk -v d="$delay" -v c="$ceiling" 'BEGIN { exit !(d <= c) }' || all_within=false
  done <"$tmp/delays"

  expect "engine attempts" "$(engine_attempts)" "1:RETRY 2:RETRY 3:RETRY"
  expect "two retries were scheduled" "$(wc -l <"$tmp/delays" | tr -d ' ')" 2
  expect_that "every drawn delay is within its ceiling" $all_within
  expect "engine run status" "$(engine_run)" DEAD_LETTERED
  expect "delivery status (set by the completion hook in the same transaction)" "$(delivery_status)" DEAD_LETTERED
  expect "no task left in the queue" "$(task_count)" 0
  expect "tenant's delivery log" "$(delivery_log)" "1:500 2:500 3:500"
  say "Step error: $(step_error)"
}

s_requeue() {
  [[ -n ${RETRY_DELIVERY:-} ]] || s_retry
  banner "requeue (F-5, ADR 0022): a fresh retry budget, continuing attempt numbers"
  say "The receiver is fixed, then the tenant requeues the dead-lettered delivery. Requeue inserts a task with \
attempt = requeued_at_attempt = 3, so the next claim is attempt 4 and the limit counts attempt - 3. Resetting \
to 0 would collide with step_attempt's unique (workflow, step, attempt) and blur the history."
  watch "a task row reappears with attempt 3, budget_from 3, used 0 (it may be claimed within a poll), then the \
delivery turns DELIVERED and step_attempt gains '4 COMPLETED'."
  pause_for "requeue it"
  DELIVERY=$RETRY_DELIVERY WF=$RETRY_WF EP=$RETRY_EP
  receiver_mode ok
  call POST "/v1/deliveries/$DELIVERY/requeue" "$TENANT_KEY"
  expect "POST /v1/deliveries/{id}/requeue" "$CODE" 202
  expect "delivery status in the response" "$(jq -r .status <<<"$BODY")" PENDING
  say "Task row right after the requeue (attempt, requeued_at_attempt, owner): $(sql "SELECT attempt, requeued_at_attempt, coalesce(lease_owner, 'none') FROM engine.task WHERE workflow_id = '$WF'")"
  wait_for "delivery after requeue" 30 status_is DELIVERED
  expect "engine attempts continue from 4" "$(engine_attempts)" "1:RETRY 2:RETRY 3:RETRY 4:COMPLETED"
  expect "tenant's delivery log" "$(delivery_log)" "1:500 2:500 3:500 4:200"
  expect "engine run status" "$(engine_run)" COMPLETED
  call POST "/v1/deliveries/$DELIVERY/requeue" "$TENANT_KEY"
  expect "requeue again, now that it is delivered" "$CODE" 409
  local other
  other=$(new_tenant "m3demo-$run-other")
  call POST "/v1/deliveries/$DELIVERY/requeue" "$other"
  expect "another tenant requeueing this delivery" "$CODE" 404
}

s_heartbeat() {
  setup
  banner "heartbeat and execution timeout"
  say "The receiver hangs. The step keeps running past the 9s lease, and that's fine: every 3s the worker's \
batched heartbeat moves run_at forward for each task it holds, fenced on lease_token. At 15s the engine's \
execution timeout fires and interrupts the handler's thread. The handler returns its own Retry within the \
1s interrupt grace, so its hook finishes the delivery log row (ADR 0023). The receiver is then fixed and \
attempt 2 delivers."
  watch "engine.task stays LEASED by one owner, with 'expires in' dropping from 9s to about 6s and jumping back \
every 3s. At about 15s step_attempt shows '1 RETRY step timed out after PT15S'."
  pause_for "run it"
  new_endpoint heartbeat
  receiver_mode hang
  send_event
  wait_running 1
  local started=$SECONDS first=$OWNER now_owner left
  local lowest=99 same=true
  while (( SECONDS - started < 13 )); do
    sleep 1
    now_owner=$(task_owner); left=$(lease_left)
    printf '       t+%2ss  owner %s  lease expires in %ss\n' "$((SECONDS - started))" "${now_owner:-none}" "${left:--}"
    [[ $now_owner == "$first" ]] || same=false
    left=${left%.*}; (( ${left:-0} < lowest )) && lowest=${left:-0}
  done
  expect_that "the same worker still holds the task 13s in, past the 9s lease" $same
  expect_that "the lease never got within 3s of expiring" test "$lowest" -ge 3
  expect_that "no other worker started attempt 2" eval '! attempt_ran 2'
  wait_for "the execution timeout" 10 outcome_is 1 RETRY
  expect "attempt 1's error" "$(sql "SELECT error FROM engine.step_attempt WHERE workflow_id = '$WF' AND attempt = 1")" \
    "step timed out after PT15S"
  # ADR 0023: the interrupted handler returned its own Retry within the grace, so its hook ran.
  expect "delivery status after the timeout (the handler's hook ran)" "$(delivery_status)" RETRYING
  expect "tenant's delivery log finishes the timed-out attempt" "$(delivery_log)" "1:error"
  call GET "/v1/deliveries/$DELIVERY/attempts" "$TENANT_KEY"
  expect "its error" "$(jq -r '.[0].error' <<<"$BODY")" "step execution timeout"
  receiver_mode ok
  wait_for "attempt 2 delivering" 30 status_is DELIVERED
  expect "engine attempts" "$(engine_attempts)" "1:RETRY 2:COMPLETED"
}

s_crash() {
  setup
  banner "crash (S-1): SIGKILL mid-step, another worker takes over"
  say "The worker running the step is killed with SIGKILL: no shutdown hook, no cleanup. Its task stays \
leased until run_at passes (at most 9s, since nobody heartbeats it any more), then the other worker claims \
it. That claim is attempt 2: the dead claim counted, because we can't know whether its call reached \
the receiver."
  watch "the task's 'expires in' counts down to 0 without jumping back, the state reads LEASE EXPIRED \
briefly, then a new owner and attempt 2. step_attempt keeps '1 -' forever: outcome unknown."
  pause_for "kill the worker"
  new_endpoint crash
  receiver_mode hang
  send_event
  wait_running 1
  local victim=$CONTAINER dead_owner=$OWNER
  local left; left=$(lease_left)
  docker kill "$victim" >/dev/null
  local killed_at=$SECONDS
  act "killed $victim with SIGKILL; its lease had ${left}s left"
  receiver_mode ok
  wait_for "another worker claiming attempt 2" 30 attempt_ran 2
  act "attempt 2 started $((SECONDS - killed_at))s after the kill, on $(container_of "$(worker_of 2)")"
  wait_for "delivery" 30 status_is DELIVERED
  expect "engine attempts (attempt 1 never reported back)" "$(engine_attempts)" "1:- 2:COMPLETED"
  expect "tenant's delivery log" "$(delivery_log)" "1:unfinished 2:200"
  expect_that "a different worker ran attempt 2" test "$(worker_of 2)" != "$dead_owner"
  expect_that "takeover waited for the lease, not longer than lease + poll + slack" test $((SECONDS - killed_at)) -le 20
  act "starting $victim again"
  docker start "$victim" >/dev/null
  wait_healthy "$victim"
}

s_zombie() {
  setup
  banner "zombie (S-2): a frozen worker comes back after losing its lease"
  say "docker pause freezes the worker's process mid-step, like a long GC pause or a network partition. It can't \
heartbeat, so after 9s the other worker claims the task (lease_token moves on) and delivers. Then the frozen \
worker is resumed. Its next heartbeat or its result carries the old token, matches no row, and the step is \
stopped and its result discarded."
  watch "the owner changes and attempt 2 completes while the first worker is frozen. After the unpause, \
nothing changes in the database: attempt 1 stays '-'. The evidence is in the zombie's log."
  pause_for "freeze the worker"
  new_endpoint zombie
  receiver_mode hang
  send_event
  wait_running 1
  local zombie=$CONTAINER
  docker pause "$zombie" >/dev/null
  act "froze $zombie"
  receiver_mode ok
  wait_for "another worker delivering while $zombie is frozen" 40 status_is DELIVERED
  act "attempt 2 delivered by $(container_of "$(worker_of 2)")"
  docker unpause "$zombie" >/dev/null
  act "resumed $zombie"
  wait_for "$zombie noticing it lost the lease" 20 zombie_noticed "$zombie"
  docker logs "$zombie" 2>&1 | grep "lease lost.*workflow=$WF" | sed -E 's/.*(StepProcessor|Worker) *: //' | cut -c1-150 | indent
  sleep 2
  expect "engine attempts (the zombie wrote nothing)" "$(engine_attempts)" "1:- 2:COMPLETED"
  expect "tenant's delivery log" "$(delivery_log)" "1:unfinished 2:200"
  expect "delivery status" "$(delivery_status)" DELIVERED
}
zombie_noticed() { docker logs "$1" 2>&1 | grep -q "lease lost.*workflow=$WF"; }

s_shutdown() {
  setup
  banner "shutdown (S-6): SIGTERM hands unfinished work back"
  say "docker stop sends SIGTERM to the worker running the step. It stops polling, gives in-flight steps 5s \
(shutdown grace) to finish, then signals the rest to release: each task goes back due now, with attempt \
decremented and its step_attempt row deleted, so the claim isn't counted. The other worker picks it up \
at once instead of waiting out a lease."
  watch "after about 5s the task reads 'due now' with no owner, attempt back to 0 and token bumped, then the other \
worker claims it as attempt 1 again. step_attempt ends with a single '1 COMPLETED' row."
  pause_for "stop the worker"
  new_endpoint shutdown
  receiver_mode hang
  send_event
  wait_running 1
  local victim=$CONTAINER owner=$OWNER since
  receiver_mode ok
  since=$(date +%s)
  local stopping=$SECONDS
  docker stop "$victim" >/dev/null
  local took=$((SECONDS - stopping))
  act "docker stop $victim took ${took}s (Docker would SIGKILL at 30s)"
  docker logs --since "$since" "$victim" 2>&1 | grep -E "returning unfinished|returned unfinished on shutdown: workflow=$WF|worker stopped" \
    | sed -E 's/.*(StepProcessor|Worker) *: //' | cut -c1-150 | indent
  expect_that "stopped after the grace, well before Docker's SIGKILL" test "$took" -ge 5 -a "$took" -lt 30
  expect "exit code (128 + SIGTERM, after the shutdown hooks ran)" "$(docker inspect -f '{{.State.ExitCode}}' "$victim")" 143
  expect_that "the worker logged returning this task" \
    eval 'docker logs --since "$since" "$victim" 2>&1 | grep -q "task returned unfinished on shutdown: workflow=$WF"'
  wait_for "the other worker delivering" 30 status_is DELIVERED
  expect "engine attempts (the returned claim left no row)" "$(engine_attempts)" "1:COMPLETED"
  expect_that "the other worker ran it" test "$(worker_of 1)" != "$owner"
  expect "tenant's delivery log (the returned attempt keeps its unfinished row)" "$(delivery_log)" "1:unfinished 1:200"
  act "starting $victim again"
  docker start "$victim" >/dev/null
  wait_healthy "$victim"
}

s_exhausted() {
  setup
  banner "exhausted (S-11): every attempt's worker dies"
  say "Each time a worker starts the step, it is killed. No attempt ever reports a result, so the retry \
check in T3 never runs. What stops the loop is the check at claim time (T2): the 4th claim sees attempts \
used 4 > 3, and dead-letters without calling the receiver. The handler's onAttemptsExhaustedWithoutResult \
hook marks the delivery DEAD_LETTERED in the same transaction."
  watch "three '-' rows appear in step_attempt, each on whichever worker is alive, about 9s apart. Then the task \
disappears with no attempt 4 row, and the status shows DEAD_LETTERED with 'attempts exhausted'."
  pause_for "start killing workers"
  new_endpoint exhausted
  receiver_mode hang
  send_event
  local n
  for n in 1 2 3; do
    wait_running "$n"
    docker kill "$CONTAINER" >/dev/null
    docker wait "$CONTAINER" >/dev/null
    act "killed $CONTAINER during attempt $n, and started it again"
    docker start "$CONTAINER" >/dev/null
  done
  wait_for "dead-lettering at the 4th claim" 40 status_is DEAD_LETTERED
  expect "engine attempts (none reported back, no 4th row)" "$(engine_attempts)" "1:- 2:- 3:-"
  expect "engine run status" "$(engine_run)" DEAD_LETTERED
  expect "step error" "$(step_error | cut -c1-19)" "attempts exhausted:"
  expect "tenant's delivery log" "$(delivery_log)" "1:unfinished 2:unfinished 3:unfinished"
  expect "no task left in the queue" "$(task_count)" 0
  act "waiting for both workers to be healthy again"
  wait_healthy steadyflow-worker-1
  wait_healthy steadyflow-worker-2
}

s_outage() {
  setup
  banner "outage (S-7): PostgreSQL stops"
  say "With the database down, nothing can be stored, so the API must not answer 2xx, and a bare 500 would \
read as 'your request is broken'. It answers 503 service_unavailable: at once when connections are refused, \
or after HikariCP's 5s connection timeout when the database doesn't answer at all. Workers log failed claims, back off, and stay up. When PostgreSQL returns, the pools \
reconnect and work flows again."
  watch "watch.sh shows docker errors while PostgreSQL is down, then resumes."
  pause_for "stop PostgreSQL"
  new_endpoint outage
  local restarts_before since
  restarts_before=$(docker inspect -f '{{.RestartCount}}' steadyflow-worker-1 steadyflow-worker-2 | tr '\n' ' ')
  since=$(date +%s)
  dc stop postgres >/dev/null 2>&1
  act "stopped PostgreSQL"
  local asked=$SECONDS
  call POST /v1/events "$TENANT_KEY" '{"during":"outage"}' "Idempotency-Key: outage-during-$run" "Event-Type: $EP_TYPE"
  expect "POST /v1/events while the database is down" "$CODE" 503
  expect "error code" "$(jq -r .error <<<"$BODY" 2>/dev/null)" service_unavailable
  act "answered in $((SECONDS - asked))s"
  call GET /v1/endpoints "$TENANT_KEY"
  expect "GET /v1/endpoints (authentication itself needs the database)" "$CODE" 503
  sleep 3
  local claims
  claims=$(dc logs --since "$since" --no-log-prefix worker 2>/dev/null | grep -c "claim failed, backing off" || true)
  act "workers logged 'claim failed, backing off' $claims times since the stop"
  expect_that "workers logged failed claims" test "$claims" -ge 1
  dc start postgres >/dev/null 2>&1
  act "started PostgreSQL"
  wait_healthy steadyflow-postgres-1
  wait_for "the API answering again" 60 api_answers
  expect "workers stayed up (restart counts unchanged)" \
    "$(docker inspect -f '{{.RestartCount}}' steadyflow-worker-1 steadyflow-worker-2 | tr '\n' ' ')" "$restarts_before"
  expect "workers still running" "$(docker inspect -f '{{.State.Running}}' steadyflow-worker-1 steadyflow-worker-2 | tr '\n' ' ')" "true true "
  send_event "outage-after-$run"
  wait_for "a delivery after the outage" 30 status_is DELIVERED
  ok "delivered after recovery"
  say "Not shown here: a worker that finishes a step during the outage retries T3 every lease/10 until its lease \
would expire (ReliabilityIT covers it)."
}
api_answers() { call GET /v1/endpoints "$TENANT_KEY"; [[ $CODE == 200 ]]; }

s_restore() {
  banner "restore: workers back on application.yaml's timings"
  docker compose -f docker-compose.yml up -d --wait >"$tmp/up.log" 2>&1 || { cat "$tmp/up.log"; die "docker compose up failed"; }
  if docker inspect -f '{{range .Config.Env}}{{println .}}{{end}}' steadyflow-worker-1 steadyflow-worker-2 \
      | grep -q 'STEADYFLOW_ENGINE_LEASEDURATION'; then
    bad "workers still carry the demo timings"
  else
    ok "workers recreated without the demo override"
  fi
}

# ---------------------------------------------------------------- main

scenarios=("$@")
[[ $# -gt 0 ]] || scenarios=(retry requeue heartbeat crash zombie shutdown exhausted outage restore)
for s in "${scenarios[@]}"; do
  case $s in
    retry|requeue|heartbeat|crash|zombie|shutdown|exhausted|outage|restore) "s_$s" ;;
    *) echo "unknown scenario: $s (see the top of $0)" >&2; exit 2 ;;
  esac
done
summary
[[ $failures == 0 ]]
