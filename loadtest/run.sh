#!/usr/bin/env bash
# M6 load baseline (F-13-i): runs loadtest/baseline.js several times (default 3) and records each run's
# numbers, with the median and spread, in loadtest/results/<UTC time>/summary.md.
#
# Each run starts its own copy of the Compose stack (deploy/docker-compose.yml: PostgreSQL, 1 API and
# 2 worker containers, the test receiver) as the Compose project "steadyflow-load", with a fresh database,
# a generated database password and a generated operator key. It never reads deploy/.env and never touches
# the "steadyflow" project. Per run:
#   1. start the stack and wait until every container is healthy
#   2. k6: WARMUP at RATE events/s (not reported), then DURATION at RATE events/s (reported)
#   3. wait until every delivery has finished (DELIVERED or DEAD_LETTERED), at most DRAIN_TIMEOUT seconds
#   4. measure delivery latency in the database (loadtest/results.sql)
#   5. save the containers' logs, then remove the stack and its volume
# While a run is going, every SAMPLE_EVERY seconds the queue (engine.task) and `docker stats` are sampled
# into queue.csv and stats.csv. loadtest/watch.sh shows a live view in another terminal.
#
# Usage, from anywhere in the repository:
#   loadtest/run.sh [runs]
# Environment, defaults in brackets: RATE [200], DURATION [10m], WARMUP [30s], TENANTS [10],
# DRAIN_TIMEOUT [600], SAMPLE_EVERY [5], KEEP_STACK [0] (1 leaves the last run's stack up for a look;
# remove it later with: loadtest/run.sh down).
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

runs=${1:-3}
case $runs in '' | *[!0-9]* | 0) echo "usage: $0 [runs], runs >= 1 | $0 down" >&2; exit 2 ;; esac
RATE=${RATE:-200}
DURATION=${DURATION:-10m}
WARMUP=${WARMUP:-30s}
TENANTS=${TENANTS:-10}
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

out="loadtest/results/$(date -u +%Y%m%dT%H%M%SZ)"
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
  echo "# Load baseline: $runs runs"
  echo
  echo "- Started: $(date -u +%Y-%m-%dT%H:%M:%SZ)"
  echo "- Commit: $commit, working tree $tree"
  echo "- Machine: $machine, $cpu, $cores cores, $memory_gb GB memory"
  echo "- Docker engine: ${docker_vm:-unknown}. Other containers running at the start: ${others:-none}"
  echo "- k6: $k6_version, on the host, reaching the API through the engine's port forwarding"
  echo "- Stack: deploy/docker-compose.yml (PostgreSQL 18.7, 1 API and 2 worker containers, test receiver), application.yaml defaults, fresh database each run"
  echo "- Load: $RATE events/s for $DURATION after $WARMUP of warm-up at the same rate, $TENANTS tenants round robin, 2 endpoints per event, about 1 KB payloads"
  echo "- Script: \`loadtest/run.sh $runs\`"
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
      sleep "$SAMPLE_EVERY"
    done
  ) &
  sampler=$!

  set +e
  OPERATOR_KEY=$operator_key API=http://127.0.0.1:$api_port RECEIVER=http://127.0.0.1:$receiver_port \
    RATE=$RATE DURATION=$DURATION WARMUP=$WARMUP TENANTS=$TENANTS SUMMARY_FILE="$dir/k6-summary.json" \
    k6 run --no-color loadtest/baseline.js 2>&1 | tee "$dir/k6.log"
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

  psql_load -f - < loadtest/results.sql > "$dir/delivery.json"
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
  jq -r '"   ingest p99 \(.k6.ingest_ms["p(99)"] // "-") ms, first attempt p95 \(.delivery.first_attempt_ms.p95 // "-") ms, drained \(.drained) in \(.drain_s) s"' "$dir/result.json"
done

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
