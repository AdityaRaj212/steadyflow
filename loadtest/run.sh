#!/usr/bin/env bash
# Load tests: runs one scenario several times (default 3) and records each run's numbers, with the median and
# spread, in loadtest/results/<UTC time>-<scenario>/summary.md. Scenarios:
#   baseline       M6, F-13-i: loadtest/baseline.js, delivery latency from loadtest/results.sql
#   noisy-tenant   M7, F-13-ii and S-9: loadtest/scenarios.js, latency by phase and group from scenarios.sql
#   slow-endpoint  M7, F-13-ii: the same files
#   many-tenants   M7, F-13-ii: the same files
# scenarios.js describes the three M7 scenarios and their phases.
#
# Each run starts its own copy of the Compose stack (deploy/docker-compose.yml: PostgreSQL, 1 API and
# 2 worker containers, the test receiver) as the Compose project "steadyflow-load", with a fresh database,
# a generated database password and a generated operator key. It never reads deploy/.env and never touches
# the "steadyflow" project. Per run:
#   1. start the stack and wait until every container is healthy
#   2. k6: baseline, WARMUP at RATE events/s (not reported), then DURATION at RATE events/s (reported);
#      the others, WARMUP, then CONTROL, TEST and AFTER, as scenarios.js describes
#   3. wait until every delivery has finished (DELIVERED or DEAD_LETTERED), at most DRAIN_TIMEOUT seconds
#   4. measure delivery latency in the database (results.sql or scenarios.sql)
#   5. save the containers' logs, then remove the stack and its volume
# While a run is going, every SAMPLE_EVERY seconds the queue (engine.task) and `docker stats` are sampled
# into queue.csv and stats.csv, and each worker's claim-size meter (steadyflow.claim.size, by pass: count is
# claim statements so far, total is tasks claimed so far, max is the largest recent claim) into claims.csv. loadtest/watch.sh shows a live view in another terminal.
#
# Usage, from anywhere in the repository:
#   loadtest/run.sh [scenario] [runs]     scenario defaults to baseline, so loadtest/run.sh 3 is the baseline
# Environment, defaults in brackets: RATE [200], WARMUP [30s], TENANTS [10], DRAIN_TIMEOUT [600],
# SAMPLE_EVERY [5], KEEP_STACK [0] (1 leaves the last run's stack up for a look; remove it later with:
# loadtest/run.sh down). Baseline only: DURATION [10m]. The others: CONTROL, TEST and AFTER [2m each];
# noisy-tenant: NOISY_MULTIPLE [10]; many-tenants: IDLE_TENANTS [990], IDLE_RATE [10].
# Needs a Docker engine with Compose, k6, jq, curl, openssl and shasum.
#
# Numbers in the summary come from k6's summary and the SQL in results.sql; nothing is estimated. The
# application runs with application.yaml's defaults: this script overrides no setting.
set -euo pipefail

root=$(cd "$(dirname "$0")/.." && pwd)
cd "$root"

project=steadyflow-load
compose_file=deploy/docker-compose.yml
api_port=18080
receiver_port=19000

# Compose interpolates the whole file for every command, so commands that don't start anything get
# placeholder values. --env-file stops Compose from reading deploy/.env, which holds your own stack's values.
compose_down() {
  POSTGRES_PASSWORD=unused OPERATOR_KEY_HASH=unused IMAGE_TAG=load \
    docker compose --project-name "$project" --env-file /dev/null -f "$compose_file" down -v --remove-orphans
}

if [ "${1:-}" = down ]; then
  compose_down
  exit
fi

usage="usage: $0 [baseline | noisy-tenant | slow-endpoint | many-tenants] [runs], runs >= 1 | $0 down"
case ${1:-} in
  baseline | noisy-tenant | slow-endpoint | many-tenants) scenario=$1; runs=${2:-3} ;;
  *) scenario=baseline; runs=${1:-3} ;;
esac
case $runs in '' | *[!0-9]* | 0) echo "$usage" >&2; exit 2 ;; esac
RATE=${RATE:-200}
DURATION=${DURATION:-10m}
WARMUP=${WARMUP:-30s}
TENANTS=${TENANTS:-10}
CONTROL=${CONTROL:-2m}
TEST=${TEST:-2m}
AFTER=${AFTER:-2m}
NOISY_MULTIPLE=${NOISY_MULTIPLE:-10}
IDLE_TENANTS=${IDLE_TENANTS:-990}
IDLE_RATE=${IDLE_RATE:-10}
phases="$WARMUP of warm-up (not reported), then control, test and after phases of $CONTROL, $TEST and $AFTER"
case $scenario in
  baseline)
    script=loadtest/baseline.js; sql=loadtest/results.sql
    load="$RATE events/s for $DURATION after $WARMUP of warm-up at the same rate, $TENANTS tenants round robin" ;;
  noisy-tenant)
    script=loadtest/scenarios.js; sql=loadtest/scenarios.sql
    load="$phases. $TENANTS quiet tenants share $RATE events/s throughout. In the test phase one noisy tenant also sends $NOISY_MULTIPLE times one quiet tenant's rate, with its ingest limit raised for it" ;;
  slow-endpoint)
    script=loadtest/scenarios.js; sql=loadtest/scenarios.sql
    load="$phases. $TENANTS tenants share $RATE events/s throughout. In the test phase one of the $(( TENANTS * 2 )) endpoints hangs on every request, longer than the request timeout; from the after phase on it answers" ;;
  many-tenants)
    script=loadtest/scenarios.js; sql=loadtest/scenarios.sql
    load="$phases. $TENANTS busy and $IDLE_TENANTS idle tenants exist. Control and after: the busy tenants send $RATE events/s. Test: the same total, $IDLE_RATE events/s of it from the idle tenants in turn" ;;
esac
DRAIN_TIMEOUT=${DRAIN_TIMEOUT:-600}
SAMPLE_EVERY=${SAMPLE_EVERY:-5}
KEEP_STACK=${KEEP_STACK:-0}

for tool in docker k6 jq curl openssl shasum; do
  command -v "$tool" > /dev/null || { echo "$tool is not installed" >&2; exit 2; }
done

secrets=$(mktemp -d)
sampler=""
keep_last=no
cleanup() {
  if [ -n "$sampler" ]; then kill "$sampler" 2> /dev/null || true; fi
  if [ "$keep_last" = no ]; then compose_down > /dev/null 2>&1 || true; fi
  rm -rf "$secrets"
}
trap cleanup EXIT
trap 'exit 130' INT TERM

compose() {
  docker compose --project-name "$project" --env-file "$secrets/stack.env" -f "$compose_file" "$@"
}
psql_load() {
  docker exec -i "$project-postgres-1" psql -U steadyflow -d steadyflow -X -q -At -v ON_ERROR_STOP=1 "$@"
}

# The ratios each M7 scenario is about, on accepted -> first attempt p95: [group, phase, over group, over phase,
# target]. The targets are the requirements' (section 3). The noisy-tenant one applies only once F-14 is built.
case $scenario in
  noisy-tenant) ratios='[["quiet", "test", "quiet", "control", "at most 2 (F-14, ADR 0031)"],
                         ["quiet", "after", "quiet", "control", ""], ["noisy", "test", "quiet", "control", ""]]' ;;
  slow-endpoint) ratios='[["healthy", "test", "healthy", "control", "at most 1.2"],
                          ["healthy", "after", "healthy", "control", ""]]' ;;
  many-tenants) ratios='[["busy", "test", "busy", "control", ""], ["idle", "test", "busy", "control", ""],
                         ["busy", "after", "busy", "control", ""]]' ;;
  *) ratios='[]' ;;
esac

# The summary of an M7 scenario: each run by phase and group, then the median and spread over the runs.
summarize_scenario() {
  jq -s -r --argjson ratios "$ratios" '
    def r1: if . == null then "-" else (. * 10 | round / 10 | tostring) end;
    def r2: if . == null then "-" else (. * 100 | round / 100 | tostring) end;
    def median: sort | if length == 0 then null elif length % 2 == 1 then .[length / 2 | floor]
                       else (.[length / 2 - 1] + .[length / 2]) / 2 end;
    def spread(f): map(select(. != null)) | if length == 0 then "-" else "\(median | f) (\(min | f) to \(max | f))" end;
    def cell($p; $g): .delivery[] | select(.phase == $p and .group == $g);
    def p95($p; $g): [cell($p; $g) | .first_attempt_ms.p95][0];
    . as $runs
    | ([$runs[].delivery[] | [.phase, .group]] | unique
       | sort_by([(.[0] as $p | ["control", "test", "after"] | index($p)), .[1]])) as $keys
    | ([$runs[].k6.streams[]? | .name] | unique
       | sort_by([(split("_")[0] as $p | ["control", "test", "after"] | index($p)), .])) as $streams
    | "",
      "## Per run",
      "",
      "| Run | k6 exit | Drained | Drain after k6 (s) | Most due tasks in the queue | Oldest due task, worst sample (s) |",
      "|---|---|---|---|---|---|",
      ($runs | to_entries[] | .key as $i | .value
        | "| \($i + 1) | \(.k6_exit) | \(.drained) | \(.drain_s) | \(.queue.max_due) | \(.queue.max_oldest_due_s) |"),
      "",
      "Delivery, by phase and endpoint group. Latency is accepted -> first attempt, in ms. Tail: seconds from the group'"'"'s last accepted event of the phase to its last first attempt.",
      "",
      "| Run | Phase | Group | Events | Deliveries | Delivered | Dead-lettered | Unfinished | More than 1 attempt | p50 | p95 | p99 | Max | Tail (s) |",
      "|---|---|---|---|---|---|---|---|---|---|---|---|---|---|",
      ($runs | to_entries[] | .key as $i | .value.delivery[]
        | "| \($i + 1) | \(.phase) | \(.group) | \(.events) | \(.deliveries) | \(.delivered) | \(.dead_lettered) | \(.unfinished) | \(.with_more_than_one_attempt) | \(.first_attempt_ms.p50 | r1) | \(.first_attempt_ms.p95 | r1) | \(.first_attempt_ms.p99 | r1) | \(.first_attempt_ms.max | r1) | \(.tail_s | r1) |"),
      "",
      "Ingest, by k6 stream (`POST /v1/events` response time as seen from the host, in ms).",
      "",
      "| Run | Stream | Rate/s | Tenants | Requests | Failed rate | Dropped | p50 | p95 | p99 | Max |",
      "|---|---|---|---|---|---|---|---|---|---|---|",
      ($runs | to_entries[] | .key as $i | .value.k6.streams[]?
        | "| \($i + 1) | \(.name) | \(.rate | r1) | \(.tenants) | \(.requests) | \(.failed_rate) | \(.dropped_iterations) | \(.ingest_ms.med | r1) | \(.ingest_ms["p(95)"] | r1) | \(.ingest_ms["p(99)"] | r1) | \(.ingest_ms.max | r1) |"),
      "",
      "## Over the runs: median (lowest to highest)",
      "",
      "| Phase | Group | First attempt p50 (ms) | p95 (ms) | p99 (ms) | Max (ms) | Tail (s) | Unfinished, all runs |",
      "|---|---|---|---|---|---|---|---|",
      ($keys[] as [$p, $g]
        | [$runs[] | cell($p; $g)] as $c
        | "| \($p) | \($g) | \($c | map(.first_attempt_ms.p50) | spread(r1)) | \($c | map(.first_attempt_ms.p95) | spread(r1)) | \($c | map(.first_attempt_ms.p99) | spread(r1)) | \($c | map(.first_attempt_ms.max) | spread(r1)) | \($c | map(.tail_s) | spread(r1)) | \($c | map(.unfinished) | add) |"),
      "",
      "| Stream | Ingest p99 (ms) | Highest failed rate | Dropped, all runs |",
      "|---|---|---|---|",
      ($streams[] as $s
        | [$runs[].k6.streams[]? | select(.name == $s)] as $c
        | "| \($s) | \($c | map(.ingest_ms["p(99)"]) | spread(r1)) | \($c | map(.failed_rate) | max) | \($c | map(.dropped_iterations) | add) |"),
      "",
      (if ($ratios | length) == 0 then empty else
        "Ratios of accepted -> first attempt p95.",
        "",
        "| Ratio | " + ([range(0; $runs | length)] | map("Run \(. + 1)") | join(" | ")) + " | Median | Spread | Target |",
        "|---|" + ([range(0; $runs | length)] | map("---|") | join("")) + "---|---|---|",
        ($ratios[] as [$g, $p, $og, $op, $target]
          | [$runs[] | (p95($p; $g)) as $a | (p95($op; $og)) as $b
             | if $a == null or $b == null or $b == 0 then null else $a / $b end] as $v
          | "| \($g) \($p) / \($og) \($op) | " + ($v | map(r2) | join(" | ")) + " | \($v | map(select(. != null)) | median | r2) | "
            + "\($v | map(select(. != null)) | if length == 0 then "-" else "\(min | r2) to \(max | r2)" end) | \($target) |")
      end),
      "",
      "Delivery latency comes from database timestamps (loadtest/scenarios.sql), so only the database clock is used.",
      "Phases run one after the other in the same stack, so they are compared within each run, not across runs."
  ' "$out"/run-*/result.json >> "$summary"
}

out="loadtest/results/$(date -u +%Y%m%dT%H%M%SZ)-$scenario"
mkdir -p "$out"
summary="$out/summary.md"

# What the runs ran on. Hardware and VM sizes are read from the system, not typed in.
commit=$(git rev-parse --short HEAD)
if [ -n "$(git status --porcelain)" ]; then tree="with uncommitted changes"; else tree="clean"; fi
machine=$( (sysctl -n hw.model 2> /dev/null || uname -m) | tr -d '\n')
cpu=$( (sysctl -n machdep.cpu.brand_string 2> /dev/null || uname -p) | tr -d '\n')
cores=$(sysctl -n hw.ncpu 2> /dev/null || nproc 2> /dev/null || echo unknown)
memory_gb=$(( $(sysctl -n hw.memsize 2> /dev/null || echo 0) / 1024 / 1024 / 1024 ))
docker_vm=$(docker info --format '{{.NCPU}} {{.MemTotal}}' 2> /dev/null \
  | awk '{ printf "%d CPUs, %.1f GiB memory", $1, $2 / 1024 / 1024 / 1024 }' || true)
others=$(docker ps --format '{{.Names}}' | grep -v "^$project-" | tr '\n' ' ' || true)
k6_version=$(k6 version | head -1)

{
  echo "# Load scenario $scenario: $runs runs"
  echo
  echo "- Started: $(date -u +%Y-%m-%dT%H:%M:%SZ)"
  echo "- Commit: $commit, working tree $tree"
  echo "- Machine: $machine, $cpu, $cores cores, $memory_gb GB memory"
  echo "- Docker engine: ${docker_vm:-unknown}. Other containers running at the start: ${others:-none}"
  echo "- k6: $k6_version, on the host, reaching the API through the engine's port forwarding"
  echo "- Stack: deploy/docker-compose.yml (PostgreSQL 18.7, 1 API and 2 worker containers, test receiver), application.yaml defaults, fresh database each run"
  echo "- Load: $load. 2 endpoints per tenant, both subscribed to every event, about 1 KB payloads"
  echo "- Script: \`loadtest/run.sh $scenario $runs\`, k6 script \`$script\`, delivery SQL \`$sql\`"
} > "$summary"

echo "== building images (log: $out/build.log)"
printf 'POSTGRES_PASSWORD=unused\nOPERATOR_KEY_HASH=unused\nIMAGE_TAG=load\n' > "$secrets/stack.env"
compose build > "$out/build.log" 2>&1

for run in $(seq 1 "$runs"); do
  dir="$out/run-$run"
  mkdir -p "$dir"
  echo "== run $run of $runs ($dir)"

  # A new password and operator key for each run's stack. They live only in $secrets and this process.
  operator_key=$(openssl rand -hex 32)
  {
    echo "POSTGRES_PASSWORD=$(openssl rand -hex 24)"
    echo "OPERATOR_KEY_HASH=$(printf %s "$operator_key" | shasum -a 256 | cut -d' ' -f1)"
    echo "IMAGE_TAG=load"
    echo "HOST_POSTGRES_PORT=15432"
    echo "HOST_API_PORT=$api_port"
    echo "HOST_MANAGEMENT_PORT=18081"
    echo "HOST_RECEIVER_PORT=$receiver_port"
  } > "$secrets/stack.env"

  compose_down > /dev/null 2>&1 || true
  compose up -d --wait --wait-timeout 240 > "$dir/up.log" 2>&1

  echo "time,due,leased,backing_off,oldest_due_s" > "$dir/queue.csv"
  echo "time,container,cpu,memory" > "$dir/stats.csv"
  echo "time,worker,pass,count,total,max" > "$dir/claims.csv"
  (
    while true; do
      now=$(date -u +%H:%M:%S)
      psql_load -F, -c "SELECT '$now',
            count(*) FILTER (WHERE lease_owner IS NULL AND run_at <= now()),
            count(*) FILTER (WHERE lease_owner IS NOT NULL),
            count(*) FILTER (WHERE lease_owner IS NULL AND run_at > now()),
            coalesce(round(extract(epoch FROM now() - min(run_at) FILTER (WHERE lease_owner IS NULL AND run_at <= now()))::numeric, 1), 0)
          FROM engine.task" >> "$dir/queue.csv" 2> /dev/null || true
      docker stats --no-stream --format "$now,{{.Name}},{{.CPUPerc}},{{.MemUsage}}" \
        $(docker ps -q --filter "label=com.docker.compose.project=$project") >> "$dir/stats.csv" 2> /dev/null || true
      for worker in $(docker ps --format '{{.Names}}' --filter "label=com.docker.compose.project=$project" \
          --filter "label=com.docker.compose.service=worker"); do
        for pass in fair fill; do
          docker exec "$worker" curl -fsS "http://localhost:8081/actuator/metrics/steadyflow.claim.size?tag=pass:$pass" 2> /dev/null \
            | jq -r --arg t "$now" --arg w "${worker#"$project"-}" --arg p "$pass" \
                '[$t, $w, $p, (.measurements[] | select(.statistic == "COUNT") | .value),
                  (.measurements[] | select(.statistic == "TOTAL") | .value),
                  (.measurements[] | select(.statistic == "MAX") | .value)] | @csv' \
            >> "$dir/claims.csv" 2> /dev/null || true
        done
      done
      sleep "$SAMPLE_EVERY"
    done
  ) &
  sampler=$!

  set +e
  OPERATOR_KEY=$operator_key API=http://127.0.0.1:$api_port RECEIVER=http://127.0.0.1:$receiver_port \
    SCENARIO=$scenario RATE=$RATE DURATION=$DURATION WARMUP=$WARMUP TENANTS=$TENANTS \
    CONTROL=$CONTROL TEST=$TEST AFTER=$AFTER NOISY_MULTIPLE=$NOISY_MULTIPLE IDLE_TENANTS=$IDLE_TENANTS \
    IDLE_RATE=$IDLE_RATE SUMMARY_FILE="$dir/k6-summary.json" \
    k6 run --no-color "$script" 2>&1 | tee "$dir/k6.log"
  k6_exit=${PIPESTATUS[0]}
  set -e
  unset operator_key

  echo "   k6 exited $k6_exit (99: a threshold was crossed); waiting for the deliveries to finish"
  drain_started=$(date +%s)
  drained=no
  while [ $(( $(date +%s) - drain_started )) -le "$DRAIN_TIMEOUT" ]; do
    left=$(psql_load -c "SELECT count(*) FROM webhook.delivery WHERE status NOT IN ('DELIVERED', 'DEAD_LETTERED')")
    if [ "$left" = 0 ]; then drained=yes; break; fi
    sleep 2
  done
  drain_s=$(( $(date +%s) - drain_started ))
  kill "$sampler" 2> /dev/null || true
  wait "$sampler" 2> /dev/null || true
  sampler=""

  psql_load -f - < "$sql" > "$dir/delivery.json"
  max_due=$(awk -F, 'NR > 1 && $2 > m { m = $2 } END { print m + 0 }' "$dir/queue.csv")
  max_oldest=$(awk -F, 'NR > 1 && $5 > m { m = $5 } END { print m + 0 }' "$dir/queue.csv")
  if [ -s "$dir/k6-summary.json" ]; then k6_json="$dir/k6-summary.json"; else echo null > "$dir/k6-missing.json"; k6_json="$dir/k6-missing.json"; fi
  jq -n --slurpfile k6 "$k6_json" --slurpfile db "$dir/delivery.json" \
    --argjson k6_exit "$k6_exit" --argjson drain_s "$drain_s" --arg drained "$drained" \
    --argjson max_due "$max_due" --argjson max_oldest "$max_oldest" \
    '{k6_exit: $k6_exit, k6: $k6[0], delivery: $db[0], drain_s: $drain_s, drained: ($drained == "yes"),
      queue: {max_due: $max_due, max_oldest_due_s: $max_oldest}}' > "$dir/result.json"

  for container in $(docker ps -a --format '{{.Names}}' --filter "label=com.docker.compose.project=$project"); do
    # Every state transition is logged, so a full run's worker logs are large; they are kept compressed.
    docker logs "$container" 2>&1 | gzip > "$dir/${container#"$project"-}.log.gz" || true
  done
  if [ "$run" -eq "$runs" ] && [ "$KEEP_STACK" = 1 ]; then
    keep_last=yes
    echo "   left the stack up: docker exec -it $project-postgres-1 psql -U steadyflow; loadtest/run.sh down removes it"
  else
    compose_down > "$dir/down.log" 2>&1
  fi
  if [ "$scenario" = baseline ]; then
    jq -r '"   ingest p99 \(.k6.ingest_ms["p(99)"] // "-") ms, first attempt p95 \(.delivery.first_attempt_ms.p95 // "-") ms, drained \(.drained) in \(.drain_s) s"' "$dir/result.json"
  else
    jq -r '(.delivery[] | "   \(.phase) \(.group): first attempt p95 \(.first_attempt_ms.p95 // "-") ms, max \(.first_attempt_ms.max // "-") ms"),
           "   drained \(.drained) in \(.drain_s) s"' "$dir/result.json"
  fi
done

if [ "$scenario" != baseline ]; then
  summarize_scenario
  echo
  cat "$summary"
  exit
fi

# The summary: one row per run, then the median and the spread (lowest to highest) over the runs.
jq -s -r --arg rate "$RATE" '
  def r1: if . == null then "-" else (. * 10 | round / 10 | tostring) end;
  def median: sort | if length == 0 then null elif length % 2 == 1 then .[length / 2 | floor]
                     else (.[length / 2 - 1] + .[length / 2]) / 2 end;
  def metrics: [
    ["Events accepted/s", (if (.delivery.events_span_s // 0) > 0 then .delivery.events / .delivery.events_span_s else null end), ""],
    ["Ingest p50 (ms)", .k6.ingest_ms.med, ""],
    ["Ingest p95 (ms)", .k6.ingest_ms["p(95)"], ""],
    ["Ingest p99 (ms)", .k6.ingest_ms["p(99)"], "< 100"],
    ["Accepted to first attempt p50 (ms)", .delivery.first_attempt_ms.p50, ""],
    ["Accepted to first attempt p95 (ms)", .delivery.first_attempt_ms.p95, "< 1000"],
    ["Accepted to first attempt p99 (ms)", .delivery.first_attempt_ms.p99, ""],
    ["Accepted to delivered p95 (ms)", .delivery.delivered_ms.p95, ""],
    ["First attempts/s", .delivery.first_attempts_per_s, ""],
    ["Most due tasks in the queue", .queue.max_due, ""],
    ["Oldest due task, worst sample (s)", .queue.max_oldest_due_s, ""],
    ["Drain after k6 (s)", .drain_s, ""]
  ];
  . as $runs
  | ($runs | map(metrics)) as $m
  | "",
    "## Per run",
    "",
    "| Run | Requests | Failed rate | Dropped iterations | Events | Deliveries | Delivered | Dead-lettered | Unfinished | More than 1 attempt | k6 exit |",
    "|---|---|---|---|---|---|---|---|---|---|---|",
    ($runs | to_entries[] | .key as $i | .value
      | "| \($i + 1) | \(.k6.requests) | \(.k6.failed_rate) | \(.k6.dropped_iterations) | \(.delivery.events) | \(.delivery.deliveries) | \(.delivery.delivered) | \(.delivery.dead_lettered) | \(.delivery.unfinished) | \(.delivery.with_more_than_one_attempt) | \(.k6_exit) |"),
    "",
    "| Metric | " + ([range(0; $runs | length)] | map("Run \(. + 1)") | join(" | ")) + " | Median | Spread | Target |",
    "|---|" + ([range(0; $runs | length)] | map("---|") | join("")) + "---|---|---|",
    (range(0; $m[0] | length) as $k
      | ($m | map(.[$k][1])) as $v
      | "| \($m[0][$k][0]) | " + ($v | map(r1) | join(" | ")) + " | \($v | map(select(. != null)) | median | r1) | "
        + "\($v | map(select(. != null)) | if length == 0 then "-" else "\(min | r1) to \(max | r1)" end) | \($m[0][$k][2]) |"),
    "",
    "Ingest latency is k6'"'"'s http_req_duration for POST /v1/events in the measured phase, as seen from the host.",
    "Delivery latency comes from database timestamps (loadtest/results.sql), so only the database clock is used.",
    "Spread is the lowest and highest value over the runs."
' "$out"/run-*/result.json >> "$summary"

echo
cat "$summary"
