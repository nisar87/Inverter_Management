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

# FINAL-09: emulator profile of the installed debug build (no keys, so the first-run screen): cold start, frames, memory, CPU,
# database size and network use. Printed as PROFILE_ lines so the review can read them from the job log.
PKG=pk.nisar.solarmaster
for i in 1 2 3; do
  adb shell am force-stop $PKG; sleep 2
  adb shell am start -W -n $PKG/.MainActivity 2>/dev/null | grep -E "TotalTime|WaitTime" | tr '\n' ' ' | sed "s/^/PROFILE_COLD_START run=$i /"; echo
done
# Frames are measured on the populated demo Home (synthetic readings; no keys, no network, no commands). The screen must be awake
# and unlocked or nothing is drawn.
adb shell input keyevent KEYCODE_WAKEUP; adb shell wm dismiss-keyguard 2>/dev/null; adb shell svc power stayon true; adb shell settings put system screen_off_timeout 1800000
adb shell pm grant $PKG android.permission.POST_NOTIFICATIONS 2>/dev/null || true
adb shell am force-stop $PKG; sleep 2
adb shell am start -W -n $PKG/.MainActivity --ez demo true --ei tab 1 2>/dev/null | grep -E "TotalTime" | sed 's/^/PROFILE_DEMO_START /'
sleep 8
adb shell dumpsys gfxinfo $PKG reset >/dev/null 2>&1
adb shell dumpsys window 2>/dev/null | grep -m1 -E "mCurrentFocus" | sed 's/^ */PROFILE_FOCUS /'
for i in $(seq 1 10); do adb shell input swipe 540 1900 540 500 300; sleep 1; adb shell input swipe 540 500 540 1900 300; sleep 1; done
adb shell dumpsys gfxinfo $PKG | grep -E "Total frames rendered|Janky frames|50th percentile|90th percentile|95th percentile|99th percentile|Slow UI thread|Slow issue draw" | sed 's/^ */PROFILE_FRAMES /'
adb exec-out screencap -p > product-review/final-profile-screen.png 2>/dev/null || true

# LAI-FINAL-07: the same scripted scrolling on the debug build and on the release configuration (not debuggable, signed with the
# debug key, never distributed), each split into the app's UI-thread time and the render thread's time, so emulator rendering limits
# are kept apart from the app's own work. Demo data only.
profile_build() {
  adb shell am force-stop $PKG; sleep 2
  adb shell am start -W -n $PKG/.MainActivity --ez demo true --ei tab 1 2>/dev/null | grep -E "TotalTime" | sed "s/^/PROFILE_START build=$1 /"
  sleep 8
  adb shell dumpsys gfxinfo $PKG reset >/dev/null 2>&1
  for i in $(seq 1 10); do adb shell input swipe 540 1900 540 500 300; sleep 1; adb shell input swipe 540 500 540 1900 300; sleep 1; done
  adb shell dumpsys gfxinfo $PKG framestats | python3 scripts/framestats.py "$1"
  adb shell dumpsys gfxinfo $PKG | grep -E "Total frames rendered|50th percentile|90th percentile" | sed "s/^ */PROFILE_FRAMES build=$1 /"
}
profile_build debug
if [ -f app/build/outputs/apk/benchmark/app-benchmark.apk ]; then
  adb install -r app/build/outputs/apk/benchmark/app-benchmark.apk >/dev/null 2>&1 || { adb uninstall $PKG >/dev/null; adb install app/build/outputs/apk/benchmark/app-benchmark.apk >/dev/null; }
  adb shell pm grant $PKG android.permission.POST_NOTIFICATIONS 2>/dev/null || true
  for i in 1 2 3; do adb shell am force-stop $PKG; sleep 2; adb shell am start -W -n $PKG/.MainActivity 2>/dev/null | grep -E "TotalTime" | sed "s/^/PROFILE_COLD_START build=release-config run=$i /"; done
  profile_build release-config
  adb shell dumpsys meminfo $PKG | grep -E "TOTAL PSS|Java Heap|Native Heap" | sed 's/^ */PROFILE_MEMORY build=release-config /'
  # Back to the debug build for the remaining debug-only probes (run-as).
  adb install -r app/build/outputs/apk/debug/app-debug.apk >/dev/null 2>&1 || { adb uninstall $PKG >/dev/null; adb install app/build/outputs/apk/debug/app-debug.apk >/dev/null; }
fi
# Which processes crashed during the run (any process on the emulator), and whether one of them was this app.
adb logcat -d -b crash 2>/dev/null | grep -E "Cmdline:|>>> |FATAL EXCEPTION|Process: " | tail -20 | sed 's/^/PROFILE_CRASH /'
echo "PROFILE_APP_CRASHES $(adb logcat -d -b crash 2>/dev/null | grep -cE "(Cmdline: |Process: |>>> )$PKG")"
adb logcat -d 2>/dev/null | grep -E "AndroidRuntime|ActivityTaskManager.*solarmaster" | tail -20 | sed 's/^/PROFILE_LOG /'
adb shell dumpsys meminfo $PKG | grep -E "TOTAL PSS|TOTAL RSS|Java Heap|Native Heap|TOTAL:" | sed 's/^ */PROFILE_MEMORY /'
adb shell top -b -n 1 -o PID,%CPU,RES,NAME 2>/dev/null | grep "$PKG" | sed 's/^ */PROFILE_CPU /'
adb shell run-as $PKG ls -l databases 2>/dev/null | sed 's/^/PROFILE_DB /'
APPUID=$(adb shell dumpsys package $PKG | grep -m1 -oE "userId=[0-9]+" | cut -d= -f2)
adb shell dumpsys netstats detail 2>/dev/null | grep -A4 "uid=$APPUID " | grep -E "rb=|tb=" | head -6 | sed 's/^ */PROFILE_NETWORK /'
cat product-review/profile-import.txt 2>/dev/null
cat product-review/profile-frames.txt 2>/dev/null
cat product-review/profile-recovery.txt 2>/dev/null
cat product-review/profile-archive.txt 2>/dev/null
# FINAL-09: the final-audit screenshots, for review from the job log (artifacts are not always reachable by the reviewer).
for f in product-review/final-*.png; do [ -f "$f" ] && echo "SCREENSHOT_B64 $(basename "$f") $(base64 -w0 "$f")"; done
exit $FAIL
