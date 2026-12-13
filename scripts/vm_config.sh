#!/bin/bash
# Adds the NON-SECRET settings for the new features as a systemd drop-in. Nothing secret, nothing is started.
# Backup stays OFF (BACKUP_ENABLED not set). AI live switch ON by owner order 12 Dec 20:45 (advice only; campaign still needs his page approval).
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
Environment=INTENSIVE_LIVE_ENABLED=1
Environment=POLL_INTERVAL_MS=60000
Environment=VENDOR_PAUSE_FILE=/var/lib/solar-master/vendor-pause.json
Environment=HOST_COLLECTS=1
Environment=HOST_AI=1
Environment=CLAUDE_MODEL=claude-sonnet-5-5
Environment=CLAUDE_INPUT_USD_PER_MTOK=2
Environment=CLAUDE_OUTPUT_USD_PER_MTOK=10
Environment=INTENSIVE_LEDGER_FILE=/var/lib/solar-master/intensive-campaign.jsonl
CONF
sudo systemctl daemon-reload
echo "settings written to $D/features.conf (no secrets). Service not started."
