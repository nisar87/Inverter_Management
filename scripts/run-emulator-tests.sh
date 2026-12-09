#!/usr/bin/env bash
# Runs the instrumented tests on the booted emulator, with the REAL Node server started on the host first (throwaway journals; no vendor
# keys, no AI, no real household data). The emulator reaches the host at 10.0.2.2.
set -u
SRV=$(mktemp -d)
mkfifo "$SRV/stdin"
nohup node server/test/harness.js "$SRV" 8787 < "$SRV/stdin" > "$SRV/out.txt" 2>&1 &
SERVER_PID=$!
sleep 365d > "$SRV/stdin" 2>/dev/null &
HOLD_PID=$!
trap 'kill $SERVER_PID $HOLD_PID 2>/dev/null' EXIT
for i in $(seq 1 30); do grep -q port "$SRV/out.txt" 2>/dev/null && break; sleep 1; done
cat "$SRV/out.txt"
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell am instrument -w -e serverPort 8787 pk.nisar.solarmaster.test/androidx.test.runner.AndroidJUnitRunner > instrumentation.txt
cat instrumentation.txt
adb pull /sdcard/Android/data/pk.nisar.solarmaster/files/review review || true
grep -Eq '^OK \([1-9][0-9]* tests?\)' instrumentation.txt
