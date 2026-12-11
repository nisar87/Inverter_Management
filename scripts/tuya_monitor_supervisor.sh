#!/bin/bash
# Keeps the read-only Tuya monitor alive. Feasibility only. One supervisor at a time.
# Stop on purpose:  touch ~/tuyaprobe/STOP   then   kill $(cat ~/tuyaprobe/lock)
D="${TUYA_PROBE_DIR:-$HOME/tuyaprobe}"
mkdir -p "$D"; chmod 700 "$D"
exec 9>"$D/supervisor.lock"
flock -n 9 || { echo "supervisor already running"; exit 0; }
export PYTHONPATH="${PYTHONPATH:-/tmp/tpd}"
rm -f "$D/STOP"
while [ ! -e "$D/STOP" ]; do
  python3 "$D/tuya_monitor.py" run 120 >> "$D/monitor.log" 2>&1
  [ -e "$D/STOP" ] && break
  sleep 15
done
