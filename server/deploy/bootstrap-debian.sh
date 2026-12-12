#!/usr/bin/env bash
# Installs the Solar Master coordination server on a fresh Debian or Ubuntu machine (for example the free Google Cloud e2-micro).
# Safe to run again. It holds NO keys and starts NOTHING: the service stays stopped until the owner has typed the secrets himself.
# Run as root:  sudo bash bootstrap-debian.sh
set -euo pipefail

REPO="https://github.com/nisar87/Inverter_Management.git"
BRANCH="${BRANCH:-main}"
APP=/opt/solar-master
STATE=/var/lib/solar-master
CONF=/etc/solar-master

[ "$(id -u)" -eq 0 ] || { echo "Run this as root: sudo bash $0"; exit 1; }

echo "1/6 Installing packages (node, openssl, git)"
export DEBIAN_FRONTEND=noninteractive
apt-get update -qq
apt-get install -y -qq nodejs openssl git ca-certificates curl >/dev/null
node -e 'if (+process.versions.node.split(".")[0] < 18) { console.error("Node 18 or newer is needed"); process.exit(1) }'

echo "2/6 Creating the service account and folders"
id solar-master >/dev/null 2>&1 || useradd --system --home "$STATE" --shell /usr/sbin/nologin solar-master
install -d -o solar-master -g solar-master -m 0700 "$STATE"
install -d -o solar-master -g solar-master -m 0750 "$CONF"

echo "3/6 Getting the server code ($BRANCH, public repository, no login)"
if [ -d "$APP/.git" ]; then
  git -C "$APP" fetch -q origin "$BRANCH" && git -C "$APP" checkout -q -f "$BRANCH" && git -C "$APP" reset -q --hard "origin/$BRANCH"
else
  git clone -q --branch "$BRANCH" "$REPO" "$APP"
fi
chown -R root:root "$APP"
echo "   code version: $(git -C "$APP" rev-parse --short HEAD)"

echo "4/6 Preparing the settings file (no secrets in it)"
if [ ! -f "$CONF/server.env" ]; then
  IP="$(curl -fsS -m 3 -H 'Metadata-Flavor: Google' http://metadata.google.internal/computeMetadata/v1/instance/network-interfaces/0/access-configs/0/external-ip 2>/dev/null || true)"
  umask 077
  cat > "$CONF/server.env" <<EOF
# Solar Master server settings. Owner solar-master, chmod 600. The owner types the secret values himself (see docs/SERVER_FREE_VM.md).
TLS_MODE=local
HOST_NAMES=${IP:-CHANGE-ME-to-the-public-IP-address}
PORT=8443
# Fixed spending ceiling for the normal AI advisor: US\$0.50 a month (500000 micro-dollars). Keeps a client request from raising it.
AI_CAP_MICRO_USD=500000
# Not set yet (the owner adds them on the server, never in chat):
#   SOLAR_API_KEY=...        the Smart Solar provider key
#   PASSCODE_HASH=...        the output of: node hash.js '<passcode of 6 or more characters>'
# AI stays OFF. Nothing below is set, so no paid request can happen:
#   INTENSIVE_LIVE_ENABLED, ANTHROPIC_API_KEY, OPENAI_API_KEY, AI_ENABLED
EOF
fi
chown solar-master:solar-master "$CONF/server.env"; chmod 600 "$CONF/server.env"

echo "5/6 Installing the service (not started)"
install -m 0644 "$APP/server/solar-master.service" /etc/systemd/system/solar-master.service
sed -i 's|^WorkingDirectory=.*|WorkingDirectory=/opt/solar-master/server|' /etc/systemd/system/solar-master.service
systemctl daemon-reload
systemctl disable --now solar-master >/dev/null 2>&1 || true

echo "6/6 Done"
echo "   Settings file : $CONF/server.env (no secrets yet)"
echo "   Service       : installed, stopped, not enabled"
echo "   Next          : the owner adds the secrets on this machine, then: sudo systemctl enable --now solar-master"
