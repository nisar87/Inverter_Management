#!/bin/bash
# Fresh fake world + pretend phone, then clean up. Usage: tools/e2e/run-smoke.sh [seconds]
set -u
cd "$(dirname "$0")/../.."
OUT=$(mktemp -d)
node tools/e2e/stack.js --out "$OUT" --port 18443 > "$OUT/stack.out" 2>&1 &
SP=$!
trap 'kill $SP 2>/dev/null; wait $SP 2>/dev/null' EXIT
for i in $(seq 1 60); do [ -f "$OUT/stack.json" ] && break; sleep 1; done
[ -f "$OUT/stack.json" ] || { cat "$OUT/stack.out"; exit 2; }
node tools/e2e/smoke.js "$OUT" "${1:-60}"
RC=$?
[ $RC -ne 0 ] && tail -n 20 "$OUT/server.log"
exit $RC
