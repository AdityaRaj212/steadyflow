#!/usr/bin/env bash
# Live view of a running load test (loadtest/run.sh): redraws loadtest/watch.sql every INTERVAL seconds
# (default 2), with the load stack's CPU and memory. Run it in a second terminal. ONCE=1 prints one frame.
# Reads only, through psql inside the load stack's PostgreSQL container, so it needs no password.
set -euo pipefail

here=$(cd "$(dirname "$0")" && pwd)
project=steadyflow-load
interval=${INTERVAL:-2}

frame() {
  docker exec -i "$project-postgres-1" psql -U steadyflow -d steadyflow -X -q -v ON_ERROR_STOP=1 -f - \
    < "$here/watch.sql"
  echo
  echo '== containers'
  docker stats --no-stream --format 'table {{.Name}}\t{{.CPUPerc}}\t{{.MemUsage}}' \
    $(docker ps -q --filter "label=com.docker.compose.project=$project")
}

if [ "${ONCE:-0}" = 1 ]; then
  frame
  exit
fi

while true; do
  out=$(frame 2>&1 || true)
  # Clear and redraw in one write, so the screen doesn't flicker.
  printf '\033[H\033[2J%s  load stack %s (Ctrl-C to stop)\n\n%s\n' "$(date +%H:%M:%S)" "$project" "$out"
  sleep "$interval"
done
