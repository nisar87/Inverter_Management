#!/usr/bin/env bash
# Audit item 2: installs FROM over a used installation, then TO over it (an update, or a rollback when TO is older code), and
# proves that the app starts, nothing crashes, no database row, schema version or setting is lost, and the databases are intact.
#   scripts/upgrade-check.sh <from.apk> <to.apk> <source tree of FROM> <schemas dir of the newest code> <label>
# The databases are made at FROM's own schema versions (read from its source), so a release that exported no schema (v1.0.37:
# history.db version 1) is covered as well. Both APKs must be signed with the same (test) key.
set -u
FROM=$1; TO=$2; FROM_TREE=$3; SCHEMAS=$4; LABEL=$5
PKG=pk.nisar.solarmaster
W=$(mktemp -d)
pull() {  # databases and settings of the stopped app into $1
  mkdir -p "$1"
  for f in history.db history.db-wal history.db-shm shared_minutes.db shared_minutes.db-wal shared_minutes.db-shm; do
    adb exec-out run-as $PKG sh -c "test -f databases/$f && cat databases/$f" > "$1/$f" 2>/dev/null; [ -s "$1/$f" ] || rm -f "$1/$f"
  done
  adb exec-out run-as $PKG sh -c "test -f shared_prefs/solar.xml && cat shared_prefs/solar.xml" > "$1/solar.xml" 2>/dev/null; [ -s "$1/solar.xml" ] || rm -f "$1/solar.xml"
  python3 - "$1" <<'PY'
import sqlite3, sys, os
for n in ("history.db", "shared_minutes.db"):
    p = os.path.join(sys.argv[1], n)
    if os.path.exists(p):
        c = sqlite3.connect(p); c.execute("PRAGMA wal_checkpoint(TRUNCATE)"); c.close()
PY
}
push() {  # file into the app's private storage
  adb push "$1" /data/local/tmp/upgrade-file >/dev/null && adb shell "run-as $PKG sh -c 'mkdir -p $(dirname $2) && cat /data/local/tmp/upgrade-file > $2'" && adb shell rm -f /data/local/tmp/upgrade-file
}
start_and_check() {  # $1 = phase; fails when the app is not running afterwards or logged a fatal exception
  adb logcat -b all -c
  adb shell am start -W -n $PKG/.MainActivity >/dev/null 2>&1
  sleep 15
  local pid; pid=$(adb shell pidof $PKG | tr -d '\r')
  local fatal; fatal=$(adb logcat -d -b crash 2>/dev/null | grep -c "$PKG" || true)
  adb shell am force-stop $PKG; sleep 2
  echo "UPGRADE_CHECK $LABEL $1 running=$([ -n "$pid" ] && echo yes || echo no) crashes=$fatal"
  [ -n "$pid" ] && [ "$fatal" = "0" ]
}
FAIL=0
adb uninstall $PKG >/dev/null 2>&1
adb install -r "$FROM" >/dev/null || { echo "UPGRADE_CHECK $LABEL install-from failed"; exit 1; }
start_and_check first-start-from || FAIL=1                       # FROM creates its own settings
python3 scripts/upgrade_fixture.py build "$FROM_TREE" "$SCHEMAS" "$W/fixture"    # a used installation's databases
for f in "$W"/fixture/*.db; do push "$f" "databases/$(basename "$f")"; adb shell "run-as $PKG rm -f databases/$(basename "$f")-wal databases/$(basename "$f")-shm"; done
pull "$W/p0"
if [ -f "$W/p0/solar.xml" ]; then
  python3 - "$W/p0/solar.xml" <<'PY'
import sys
p = sys.argv[1]; x = open(p).read()
x = x.replace("</map>", '    <string name="upgrade_check_marker">kept</string>\n    <boolean name="upgrade_check_flag" value="true" />\n</map>')
open(p, "w").write(x)
PY
  push "$W/p0/solar.xml" shared_prefs/solar.xml
fi
start_and_check used-from || FAIL=1                              # FROM works with its used data
pull "$W/before"; python3 scripts/upgrade_fixture.py snapshot "$W/before" > "$W/before.json"
adb install -r -d "$TO" >/dev/null || { echo "UPGRADE_CHECK $LABEL install-to failed"; exit 1; }
start_and_check after-change || FAIL=1
pull "$W/after"; python3 scripts/upgrade_fixture.py snapshot "$W/after" > "$W/after.json"
python3 scripts/upgrade_fixture.py compare "$W/before.json" "$W/after.json" | sed "s/^/$LABEL /" || FAIL=1
python3 scripts/upgrade_fixture.py compare "$W/before.json" "$W/after.json" >/dev/null || FAIL=1
adb uninstall $PKG >/dev/null 2>&1
echo "UPGRADE_CHECK $LABEL result=$([ $FAIL = 0 ] && echo PASSED || echo FAILED)"
exit $FAIL
