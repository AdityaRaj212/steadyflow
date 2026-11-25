#!/usr/bin/env bash
# Runs the whole chaos suite several times in a row (default 3, M5's acceptance) and records each run's
# PASS/FAIL table and duplicate counts in chaos/results/<UTC time>/summary.md.
#
# Each run is `./mvnw -B -pl chaos clean verify -Pchaos`, so it rebuilds the images from this checkout and
# starts from an empty chaos/target. Every run is kept: its scenario reports, its Maven log and every
# container's log go to chaos/results/<UTC time>/run-<n>/ (*.log files are ignored by git).
#
# Usage, from anywhere in the repository:
#   chaos/run-suite.sh [runs]
# Needs a running Docker engine, as for the chaos suite itself. With colima on macOS, Testcontainers may also
# need TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock.
#
# Exits 0 only if every run passed. Numbers in the summary come from the test reports and this script's clock;
# nothing is estimated.
set -euo pipefail

runs=${1:-3}
case $runs in '' | *[!0-9]* | 0) echo "usage: $0 [runs], runs >= 1" >&2; exit 2 ;; esac

root=$(cd "$(dirname "$0")/.." && pwd)
cd "$root"
out="chaos/results/$(date -u +%Y%m%dT%H%M%SZ)"
mkdir -p "$out"
summary="$out/summary.md"

# The attribute $2 of the <testsuite> element in failsafe report $1.
attr() { grep -o '<testsuite [^>]*>' "$1" | head -1 | sed -n "s/.* $2=\"\([^\"]*\)\".*/\1/p"; }

# What the suite ran on. Hardware and VM sizes are read from the system, not typed in.
commit=$(git rev-parse --short HEAD)
if [ -n "$(git status --porcelain)" ]; then tree="with uncommitted changes"; else tree="clean"; fi
machine=$( (sysctl -n hw.model 2>/dev/null || uname -m) | tr -d '\n')
memory_gb=$(( $(sysctl -n hw.memsize 2>/dev/null || echo 0) / 1024 / 1024 / 1024 ))
docker_vm=$(docker info --format '{{.NCPU}} {{.MemTotal}}' 2>/dev/null \
  | awk '{ printf "%d CPUs, %.1f GiB memory", $1, $2 / 1024 / 1024 / 1024 }' || true)
docker_vm=${docker_vm:-unknown}
java_version=$(java -version 2>&1 | head -1)

{
  echo "# Chaos suite: $runs runs"
  echo
  echo "- Started: $(date -u +%Y-%m-%dT%H:%M:%SZ)"
  echo "- Commit: $commit, working tree $tree"
  echo "- Machine: $machine, $memory_gb GB memory; Docker engine: $docker_vm"
  echo "- Java: $java_version"
  echo "- Each run: \`./mvnw -B -pl chaos clean verify -Pchaos\`"
  echo
  echo "Result is the JUnit result, which includes the invariant checker and the scenario's own assertions."
  echo "Invariants is the checker's verdict alone. Duplicates are deliveries the receiver applied more than once,"
  echo "which at-least-once delivery permits; they are counted, not hidden."
} > "$summary"

passed_runs=0
for run in $(seq 1 "$runs"); do
  dir="$out/run-$run"
  mkdir -p "$dir"
  echo "== run $run of $runs (log: $dir/maven.log)"
  started=$(date +%s)
  if ./mvnw -B -pl chaos clean verify -Pchaos > "$dir/maven.log" 2>&1; then maven=0; else maven=$?; fi
  seconds=$(( $(date +%s) - started ))
  cp -R chaos/target/chaos-reports/. "$dir/" 2>/dev/null || true

  rows=""
  run_ok=yes
  found=0
  for xml in chaos/target/failsafe-reports/TEST-*.xml; do
    [ -e "$xml" ] || continue
    found=$((found + 1))
    class=$(attr "$xml" name); class=${class##*.}
    tests=$(attr "$xml" tests); failures=$(attr "$xml" failures); errors=$(attr "$xml" errors)
    took=$(attr "$xml" time)
    if [ "$tests" -gt 0 ] && [ "$failures" -eq 0 ] && [ "$errors" -eq 0 ]; then result=PASS; else result=FAIL; run_ok=no; fi
    scenarios=$( (grep -o 'Chaos scenario: [A-Za-z0-9-]*' "$xml" || true) | sed 's/Chaos scenario: //' | sort -u)
    cases=$(printf '%s\n' "$scenarios" | grep -c . || true)
    if [ "$cases" -eq 1 ]; then
      # A fault scenario: one report, with the checker's verdict and the duplicate count.
      report="chaos/target/chaos-reports/$scenarios.txt"
      if [ -f "$report" ]; then
        invariants=$(sed -n 's/^  result: //p' "$report")
        invariants=${invariants:-unknown}
        duplicates=$(sed -n 's/^  duplicates at the receiver: //p' "$report")
      else
        invariants="no report"; duplicates="-"
      fi
      rows="$rows| $scenarios | $class | $result | $invariants | $duplicates | $took |"$'\n'
    else
      # The checker's own test: many small cases, no fault and no meaningful duplicate count.
      rows="$rows| checker self-test ($cases cases) | $class | $result | - | - | $took |"$'\n'
    fi
  done
  if [ "$found" -eq 0 ] || [ "$maven" -ne 0 ]; then run_ok=no; fi
  if [ "$run_ok" = yes ]; then verdict=PASS; passed_runs=$((passed_runs + 1)); else verdict=FAIL; fi

  {
    echo
    echo "## Run $run: $verdict ($seconds s, Maven exit code $maven)"
    echo
    if [ "$found" -eq 0 ]; then
      echo "No test reports: the build failed before the tests ran. See run-$run/maven.log."
    else
      echo "| Scenario | Test class | Result | Invariants | Duplicates | Time (s) |"
      echo "|---|---|---|---|---|---|"
      printf '%s' "$rows" | sort
    fi
  } >> "$summary"
  echo "   $verdict in $seconds s"
done

{
  echo
  echo "## Overall"
  echo
  echo "$passed_runs of $runs runs passed."
} >> "$summary"
echo "summary: $summary"
[ "$passed_runs" -eq "$runs" ]
