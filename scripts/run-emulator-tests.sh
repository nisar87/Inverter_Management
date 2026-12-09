#!/usr/bin/env bash
# Runs the instrumented tests on the booted emulator. The Room integration tests talk to the REAL Node server (throwaway journals; no
# vendor keys, no AI, no household data) on the host at 10.0.2.2. Each of those tests gets a brand-new server, so none depends on
# another's installation state.
#
# Every run uses raw instrumentation output (-r) so that each test is recorded by name in test-manifest.tsv; the verdict comes from
# the per-test results, not from a summary line. Failed, errored, crashed or missing tests fail the job; skipped tests are listed.
set -u
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
RUNNER=pk.nisar.solarmaster.test/androidx.test.runner.AndroidJUnitRunner
CLS=pk.nisar.solarmaster.RoomSyncIntegrationTest
MANIFEST=test-manifest.tsv
printf 'run\tclass\ttest\tresult\n' > "$MANIFEST"
: > instrumentation.txt
FAIL=0

adb shell am instrument -r -w -e notClass $CLS $RUNNER > run-main.txt
cat run-main.txt >> instrumentation.txt
python3 scripts/instrumentation_manifest.py run-main.txt "$MANIFEST" main || FAIL=1

EXPECTED=0
for M in $(grep -oE '@Test[[:space:]]+fun[[:space:]]+[A-Za-z0-9_]+\(\)' app/src/androidTest/java/pk/nisar/solarmaster/RoomSyncIntegrationTest.kt | sed -E 's/.*fun[[:space:]]+([A-Za-z0-9_]+)\(\)/\1/'); do
  EXPECTED=$((EXPECTED+1))
  SRV=$(mktemp -d); mkfifo "$SRV/stdin"
  nohup node server/test/harness.js "$SRV" 8787 < "$SRV/stdin" > "$SRV/out.txt" 2>&1 &
  SERVER_PID=$!
  sleep 600 > "$SRV/stdin" 2>/dev/null &
  HOLD_PID=$!
  for i in $(seq 1 30); do grep -q port "$SRV/out.txt" 2>/dev/null && break; sleep 1; done
  cat "$SRV/out.txt"
  echo "== $M ==" | tee -a instrumentation.txt
  adb shell am instrument -r -w -e serverPort 8787 -e class "$CLS#$M" $RUNNER > run-one.txt
  cat run-one.txt >> instrumentation.txt
  python3 scripts/instrumentation_manifest.py run-one.txt "$MANIFEST" "room-node" || FAIL=1
  kill $SERVER_PID $HOLD_PID 2>/dev/null; wait $SERVER_PID 2>/dev/null
done
[ "$EXPECTED" -gt 0 ] || { echo "No Room/Node integration tests were discovered"; FAIL=1; }

echo "== Instrumentation manifest =="
cat "$MANIFEST"
awk -F'\t' 'NR>1 {n[$4]++} END {for (k in n) printf "%s=%d\n", k, n[k]}' "$MANIFEST" | sort | tee manifest-summary.txt

adb pull /sdcard/Android/data/pk.nisar.solarmaster/files/review review || true
adb pull /sdcard/Android/data/pk.nisar.solarmaster/files/product-review product-review || true
exit $FAIL
