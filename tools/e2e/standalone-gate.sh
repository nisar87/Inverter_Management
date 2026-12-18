#!/usr/bin/env bash
# Runs inside the emulator: installs the app fresh, starts it with no inverter key, and checks it stays alive and shows its first screen.
# usage: tools/e2e/standalone-gate.sh <apk>
set -u
cd "$(dirname "$0")/../.."
APK=${1:?apk path}
PKG=pk.nisar.solarmaster
OUT=$PWD/e2e-out; rm -rf "$OUT"; mkdir -p "$OUT/shots"
adb install -r -t "$APK" || exit 2
adb shell pm grant $PKG android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true
adb logcat -b all -c
adb shell am start -W -n $PKG/.MainActivity >/dev/null 2>&1
sleep 20
adb exec-out screencap -p > "$OUT/shots/first-run.png"
adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; adb pull /sdcard/ui.xml "$OUT/ui.xml" >/dev/null 2>&1
adb logcat -d -b all > "$OUT/logcat.log" 2>&1
FAIL=0
pid=$(adb shell pidof $PKG | tr -d '\r')
[ -n "$pid" ] && echo "ok: app process alive ($pid)" || { echo "FAIL: app process is not running"; FAIL=1; }
crashes=$(grep -c "FATAL EXCEPTION" "$OUT/logcat.log" || true)
[ "$crashes" = "0" ] && echo "ok: no crash" || { echo "FAIL: $crashes crash(es)"; grep -A12 "FATAL EXCEPTION" "$OUT/logcat.log" | head -40; FAIL=1; }
anr=$(grep -c "ANR in $PKG" "$OUT/logcat.log" || true)
[ "$anr" = "0" ] && echo "ok: no ANR" || { echo "FAIL: ANR"; FAIL=1; }
if grep -qi "API key\|Connect" "$OUT/ui.xml" 2>/dev/null; then echo "ok: first-run screen asks for the inverter key"; else echo "FAIL: first-run screen not found"; head -c 1500 "$OUT/ui.xml"; FAIL=1; fi
# stay open another minute with no key: nothing should crash while idle
sleep 60
adb logcat -d -b crash > "$OUT/crash.log" 2>&1
[ -s "$OUT/crash.log" ] && grep -q "$PKG" "$OUT/crash.log" && { echo "FAIL: crash while idle"; FAIL=1; } || echo "ok: idle minute without crash"
exit $FAIL
