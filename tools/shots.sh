#!/usr/bin/env bash
# Takes screenshots of the demo-data screens on a running emulator. Output: shots/*.png
set -u
mkdir -p shots
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell pm grant pk.nisar.solarmaster android.permission.POST_NOTIFICATIONS || true
names=(home energy activity)
for theme in dark light; do
  for t in 0 1 2; do
    adb shell am force-stop pk.nisar.solarmaster
    d=true; [ $theme = light ] && d=false
    adb shell am start -n pk.nisar.solarmaster/.MainActivity --ez demo true --ez dark $d --ei tab $t
    sleep 6
    adb exec-out screencap -p > shots/${names[$t]}_$theme.png
  done
done
ls -l shots
