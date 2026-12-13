#!/usr/bin/env bash
# Runs inside the emulator: fake vendor + REAL server on this machine, then the human-like walk. Output in e2e-out/.
# usage: tools/e2e/run-gate.sh <apk> [home-minutes]
set -u
cd "$(dirname "$0")/../.."
APK=${1:?apk path}; MIN=${2:-10}
OUT=$PWD/e2e-out; rm -rf "$OUT"; mkdir -p "$OUT/shots"
node tools/e2e/stack.js --out "$OUT" --host 10.0.2.2 --port 18443 > "$OUT/stack.out" 2>&1 &
SP=$!
cleanup() { kill $SP 2>/dev/null; wait $SP 2>/dev/null; }
trap cleanup EXIT
for i in $(seq 1 90); do [ -f "$OUT/stack.json" ] && break; sleep 1; done
[ -f "$OUT/stack.json" ] || { echo "stack did not start"; cat "$OUT/stack.out"; exit 2; }
echo "--- 1/2 pretend phone (Node), 45 s"
node tools/e2e/smoke.js "$OUT" 45 || { echo "smoke failed"; tail -n 30 "$OUT/server.log"; exit 1; }
# the pretend phone used the first pairing link; make a fresh one for the real app
node tools/e2e/stack-link.js "$OUT" || exit 2
adb install -r -t "$APK" || exit 2
echo "--- 2/2 emulator walk, Home soak ${MIN} min"
python3 tools/e2e/walk.py "$OUT" "$OUT/shots" "$MIN"
RC=$?
tail -n 20 "$OUT/server.log" > "$OUT/server-tail.log"
exit $RC
