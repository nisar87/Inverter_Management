#!/usr/bin/env bash
# Owner-only helper: type the Tuya breaker Device ID and local key on the SERVER.
# Nothing is echoed, printed, logged or passed on a command line. Output file is mode 0600.
# Run it yourself in the server terminal:   bash enter_tuya_secrets.sh
set -u
umask 077
D="${SOLAR_PRIVATE_DIR:-$HOME/solar-master-private}"
mkdir -p "$D" && chmod 700 "$D"
F="$D/tuya.env"
if [ -e "$F" ]; then echo "A saved entry already exists. Delete it yourself first if you want to replace it."; exit 1; fi
if [ -s "$D/tuya_device_id.txt" ]; then ID="$(tr -d '\r\n ' < "$D/tuya_device_id.txt")"; echo "Using the Device ID already saved on this server."
else read -r -s -p "Tuya Device ID (nothing will show as you type): " ID; echo; fi
read -r -s -p "Tuya local key (16 characters, nothing will show): " KEY; echo
read -r -s -p "Type the local key again to confirm: " KEY2; echo
if [ "$KEY" != "$KEY2" ]; then echo "The two local keys did not match. Nothing saved."; exit 1; fi
if [ "${#KEY}" -ne 16 ] || ! [[ "$KEY" =~ ^[[:graph:]]{16}$ ]]; then echo "Local key must be exactly 16 visible characters (letters, digits or symbols, no spaces). Nothing saved."; exit 1; fi
if ! [[ "$ID" =~ ^[0-9A-Za-z]{8,40}$ ]]; then echo "Device ID looks wrong (8-40 letters or digits). Nothing saved."; exit 1; fi
T="$(mktemp "$D/.tmp.XXXXXX")"
printf 'TUYA_DEVICE_ID=%s\nTUYA_LOCAL_KEY=%s\n' "$ID" "$KEY" > "$T"
chmod 600 "$T" && mv "$T" "$F" && sync
unset ID KEY KEY2
echo "Saved to $F (mode 600). Nothing was displayed."
ls -l "$F" | awk '{print $1, $5" bytes"}'
