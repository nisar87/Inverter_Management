#!/usr/bin/env bash
# Runs the instrumented tests on the booted emulator. The Room integration tests talk to the REAL Node server (throwaway journals; no
# vendor keys, no AI, no household data) on the host at 10.0.2.2. Each of those tests gets a brand-new server, so none depends on
# another's installation state.
set -u
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
RUNNER=pk.nisar.solarmaster.test/androidx.test.runner.AndroidJUnitRunner
CLS=pk.nisar.solarmaster.RoomSyncIntegrationTest
: > instrumentation.txt
FAIL=0

adb shell am instrument -w -e notClass $CLS $RUNNER > run-main.txt
cat run-main.txt; cat run-main.txt >> instrumentation.txt
grep -Eq '^OK \([1-9][0-9]* tests?\)' run-main.txt || FAIL=1

for M in $(grep -oE 'fun [A-Za-z0-9_]+\(\)' app/src/androidTest/java/pk/nisar/solarmaster/RoomSyncIntegrationTest.kt | sed -E 's/fun ([A-Za-z0-9_]+)\(\)/\1/' | grep -vE '^(setUp|tearDown|masterAndSecond|seedMaster|ownerCode|t)$'); do
  SRV=$(mktemp -d); mkfifo "$SRV/stdin"
  nohup node server/test/harness.js "$SRV" 8787 < "$SRV/stdin" > "$SRV/out.txt" 2>&1 &
  SERVER_PID=$!
  sleep 600 > "$SRV/stdin" 2>/dev/null &
  HOLD_PID=$!
  for i in $(seq 1 30); do grep -q port "$SRV/out.txt" 2>/dev/null && break; sleep 1; done
  cat "$SRV/out.txt"
  echo "== $M ==" | tee -a instrumentation.txt
  adb shell am instrument -w -e serverPort 8787 -e class "$CLS#$M" $RUNNER > run-one.txt
  cat run-one.txt; cat run-one.txt >> instrumentation.txt
  grep -Eq '^OK \([1-9][0-9]* tests?\)' run-one.txt || FAIL=1
  kill $SERVER_PID $HOLD_PID 2>/dev/null; wait $SERVER_PID 2>/dev/null
done

adb pull /sdcard/Android/data/pk.nisar.solarmaster/files/review review || true
adb pull /sdcard/Android/data/pk.nisar.solarmaster/files/product-review product-review || true
exit $FAIL
