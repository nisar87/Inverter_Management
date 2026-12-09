#!/usr/bin/env bash
# Only for a disposable GitHub Android emulator. Never point at a real installation.
set -euo pipefail
if [[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" != "1" ]]; then
  echo "Refusing to profile a non-emulator target." >&2
  exit 1
fi
: "$1" "$2" "$3"
baseline="$1"
candidate="$2"
out="$3"
mkdir -p "$out"
package=pk.nisar.solarmaster
activity="$package/.MainActivity"
test_package="$package.test"

# Neither variant has user data or credentials. Keep the emulator disconnected
# from Wi-Fi/mobile networks as a further guard; no real provider work is required.
adb shell svc wifi disable
adb shell svc data disable
adb shell settings put global window_animation_scale 0
adb shell settings put global transition_animation_scale 0
adb shell settings put global animator_duration_scale 0
adb shell settings put system font_scale 1.0
adb shell wm size > "$out/device-profile.txt"
adb shell wm density >> "$out/device-profile.txt"
adb shell getprop ro.build.version.sdk >> "$out/device-profile.txt"
adb shell getprop ro.product.model >> "$out/device-profile.txt"
adb shell dumpsys display > "$out/display.txt"
adb shell settings get global animator_duration_scale >> "$out/device-profile.txt"
adb shell settings get system font_scale >> "$out/device-profile.txt"
adb version >> "$out/device-profile.txt"
uname -a >> "$out/device-profile.txt"

run_variant() {
  local variant="$1" worktree="$2" dest="$out/$1"
  mkdir -p "$dest"
  git -C "$worktree" rev-parse HEAD > "$dest/commit.txt"
  adb uninstall "$test_package" >/dev/null 2>&1 || true
  adb uninstall "$package" >/dev/null 2>&1 || true
  adb install "$worktree/app/build/outputs/apk/debug/app-debug.apk"
  adb install "$worktree/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"
  adb shell pm grant "$package" android.permission.POST_NOTIFICATIONS
  # First-run secure store/database setup is separately preserved, not included in
  # repeated cold-process timings. No actual keys, device identity or bill history.
  adb shell am start -W -S -n "$activity" --ez demo true --ez dark true > "$dest/first-start.txt"
  grep -q 'Status: ok' "$dest/first-start.txt"
  sleep 2
  for i in 1 2 3; do
    adb shell am start -W -S -n "$activity" --ez demo true --ez dark true > "$dest/cold-$i.txt"
    grep -q 'Status: ok' "$dest/cold-$i.txt"
    sleep 2
    adb shell dumpsys meminfo "$package" > "$dest/start-$i-meminfo.txt"
    adb shell input keyevent KEYCODE_HOME
    sleep 1
    adb shell am start -W -n "$activity" --ez demo true --ez dark true > "$dest/resume-$i.txt"
    grep -q 'Status: ok' "$dest/resume-$i.txt"
    sleep 1
  done
  adb shell am force-stop "$package"
  adb shell am instrument -w -e class "$package.quality.QualityProfileFixtureTest" "$test_package/androidx.test.runner.AndroidJUnitRunner" > "$dest/instrumentation.txt"
  cat "$dest/instrumentation.txt"
  grep -Eq '^OK \(1 test\)' "$dest/instrumentation.txt"
  adb pull "/sdcard/Android/data/$package/files/quality-profile" "$dest/fixture"
  test -s "$dest/fixture/metrics.tsv"
  adb shell am force-stop "$package"
}

# Record actual execution order, including for failed/partial runs.
: > "$out/measurement-order.txt"
ordered_variant() {
  printf '%s\n' "$1" >> "$out/measurement-order.txt"
  run_variant "$@"
}
if [[ "${5:-}" == "reverse" ]]; then
  ordered_variant candidate "$candidate"
  if [[ -n "${4:-}" ]]; then ordered_variant pre_optimization "$4"; fi
  ordered_variant baseline "$baseline"
else
  ordered_variant baseline "$baseline"
  if [[ -n "${4:-}" ]]; then ordered_variant pre_optimization "$4"; fi
  ordered_variant candidate "$candidate"
fi
