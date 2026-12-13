#!/usr/bin/env bash
# Takes screenshots of every screen (demo data) on a running emulator. Output: shots/*.png
set -u
mkdir -p shots
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell pm grant pk.nisar.solarmaster android.permission.POST_NOTIFICATIONS || true
adb shell settings put global hide_error_dialogs 1 || true
sleep 20
shot() { # name tab sub settings theme [scroll]
  adb shell am force-stop pk.nisar.solarmaster
  d=true; [ "$5" = light ] && d=false
  adb shell am start -n pk.nisar.solarmaster/.MainActivity --ez demo true --ez dark $d --ei tab $2 --ei sub $3 --ez settings $4
  sleep 5
  adb exec-out screencap -p > shots/$1_$5.png
  if [ "${6:-}" = scroll ]; then
    adb shell input swipe 540 1800 540 600 400; sleep 1
    adb exec-out screencap -p > shots/$1_more_$5.png
  fi
}
for theme in dark light; do
  shot 01_home 0 0 false $theme scroll
  shot 02_live 3 0 false $theme
  shot 03_energy_meters 1 0 false $theme scroll
  shot 04_energy_history 1 1 false $theme scroll
  shot 05_energy_forecast 1 2 false $theme scroll
  shot 06_energy_battery 1 3 false $theme scroll
  shot 07_energy_loads 1 4 false $theme
  shot 08_activity_decisions 2 0 false $theme
  shot 09_activity_switching 2 1 false $theme
  shot 10_activity_alerts 2 2 false $theme
  shot 11_activity_changes 2 3 false $theme
  shot 12_activity_maintenance 2 4 false $theme
  shot 13_activity_reports 2 5 false $theme
  shot 14_activity_phones 2 6 false $theme
  shot 15_settings 0 0 true $theme scroll
done
ls -l shots
