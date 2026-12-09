#!/usr/bin/env bash
# Dedicated disposable emulator, independent suites, fail the job after collecting ALL evidence.
set -euo pipefail
if [[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" != 1 ]]; then
  echo "Refusing to run synthetic tests on a non-emulator." >&2
  exit 1
fi
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
mkdir -p product-review
remote=/sdcard/Android/data/pk.nisar.solarmaster/files/product-review
pkg=pk.nisar.solarmaster
runner="$pkg.test/androidx.test.runner.AndroidJUnitRunner"
adb shell wm size > device-profile.txt
adb shell wm density >> device-profile.txt
adb shell getprop ro.build.version.sdk >> device-profile.txt
git rev-parse HEAD >> device-profile.txt
printf 'suite\texpected_tests\texpected_pngs\tactual_pngs\tresult\n' > suite-results.tsv
failed=0
run_suite() {
  local name="$1" klass="$2" expected="$3" captures="$4"
  local log="$name-instrumentation.txt" result=PASS count=0
  adb shell am force-stop "$pkg" || true
  adb shell rm -rf "$remote" || true
  if ! adb shell am instrument -w -e class "$pkg.$klass" "$runner" > "$log" 2>&1; then
    result=FAIL
  fi
  cat "$log"
  if ! grep -Eq "^OK \\($expected tests?\\)" "$log" || grep -Eq 'FAILURES!!!|INSTRUMENTATION_FAILED|Process crashed' "$log"; then
    result=FAIL
  fi
  mkdir -p "product-review/$name"
  if ! adb pull "$remote/." "product-review/$name/"; then
    result=FAIL
  fi
  count="$(find "product-review/$name" -name '*.png' -size +0c | wc -l)"
  if [[ "$count" -ne "$captures" ]]; then
    result=FAIL
  fi
  printf '%s\t%s\t%s\t%s\t%s\n' "$name" "$expected" "$captures" "$count" "$result" >> suite-results.tsv
  if [[ "$result" != PASS ]]; then failed=1; fi
}
run_suite planning ProductPlanningUiTest 5 8
run_suite home HomeDashboardUiTest 4 7
run_suite evidence ProductEvidenceUiTest 5 6
run_suite adaptive quality.AdaptiveQualityUiTest 4 6
run_suite finance quality.BillFinanceUiTest 3 4
run_suite extended quality.EvidenceAndPhotoUiTest 5 5
run_suite historical quality.HistoricalEvidenceUiTest 4 4
# Full regression still runs if a focused suite fails. No positive-count loophole.
adb shell am force-stop "$pkg" || true
full=PASS
if ! adb shell am instrument -w "$runner" > full-instrumentation.txt 2>&1; then full=FAIL; fi
cat full-instrumentation.txt
if ! grep -Eq '^OK \(50 tests\)' full-instrumentation.txt || grep -Eq 'FAILURES!!!|INSTRUMENTATION_FAILED|Process crashed' full-instrumentation.txt; then full=FAIL; fi
printf 'full\t50\t-\t-\t%s\n' "$full" >> suite-results.tsv
if [[ "$full" != PASS ]]; then failed=1; fi
cat suite-results.tsv
exit "$failed"
