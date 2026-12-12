#!/bin/bash
# Adds the NON-SECRET settings for the new features as a systemd drop-in. Nothing secret, nothing is started.
# Backup stays OFF (BACKUP_ENABLED not set). AI stays as in server.env. Run: bash vm_config.sh
set -eu
D=/etc/systemd/system/solar-master.service.d
sudo mkdir -p "$D"
sudo tee "$D/features.conf" >/dev/null <<'CONF'
[Service]
Environment=CONFIG_FILE=/var/lib/solar-master/config.jsonl
Environment=PLAYBOOK_FILE=/var/lib/solar-master/playbook.json
Environment=LOAD_LOG_FILE=/var/lib/solar-master/load-log.jsonl
Environment=METER_ID=B
Environment=METER_FILE=/var/lib/solar-master/meter-b.json
Environment=METER_START_READING=13776
Environment=METER_START_USED=57
Environment=METER_LIMIT=170
Environment=METER_READING_DAY=28
Environment=METER_START_DATE=2026-12-12
Environment=BACKUP_DIR=/var/lib/solar-master
CONF
sudo systemctl daemon-reload
echo "settings written to $D/features.conf (no secrets). Service not started."
