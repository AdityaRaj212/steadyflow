#!/usr/bin/env bash
# Live database view for the M3 demo: redraws deploy/demo/watch.sql every second.
# Run it in a second terminal next to deploy/demo/m3.sh.
#
# Usage: deploy/demo/watch.sh [tenant-name-pattern] [deliveries]
#   tenant-name-pattern  SQL LIKE pattern, default 'm3demo-%' (every demo run); use '%' for all tenants
#   deliveries           how many recent deliveries to show, default 8
# Environment: INTERVAL (seconds between redraws, default 1), ONCE=1 to print one frame and exit.
# Reads only, through psql inside the postgres container, so it needs no password and no client on the host.
set -euo pipefail

here=$(cd "$(dirname "$0")" && pwd)
tenant=${1:-m3demo-%}
limit=${2:-8}
interval=${INTERVAL:-1}

frame() {
  docker compose -f "$here/../docker-compose.yml" exec -T postgres \
    psql -U steadyflow -d steadyflow -X -q -v ON_ERROR_STOP=1 -v tenant="$tenant" -v limit="$limit" -f - \
    < "$here/watch.sql"
}

if [[ ${ONCE:-0} == 1 ]]; then
  frame
  exit
fi

while true; do
  out=$(frame 2>&1 || true)
  # Clear and redraw in one write, so the screen doesn't flicker.
  printf '\033[H\033[2J%s  tenants LIKE %s, latest %s deliveries (Ctrl-C to stop)\n\n%s\n' \
    "$(date +%H:%M:%S)" "$tenant" "$limit" "$out"
  sleep "$interval"
done
