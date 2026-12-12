#!/usr/bin/env bash
# Owner-only helper: type the Smart Solar provider API key on the SERVER. Silent, stored only (mode 0600). Makes no request.
set -u
umask 077
D="${SOLAR_PRIVATE_DIR:-$HOME/solar-master-private}"
mkdir -p "$D" && chmod 700 "$D"
F="$D/solar.env"
if [ -e "$F" ]; then echo "A saved key already exists. Delete it yourself first if you want to replace it."; exit 1; fi
read -r -s -p "Smart Solar API key (nothing will show as you type): " K; echo
read -r -s -p "Type it again to confirm: " K2; echo
if [ "$K" != "$K2" ]; then echo "The two entries did not match. Nothing saved."; exit 1; fi
if ! [[ "$K" =~ ^[[:graph:]]{8,200}$ ]]; then echo "That does not look like a key (8 to 200 visible characters, no spaces). Nothing saved."; exit 1; fi
T="$(mktemp "$D/.tmp.XXXXXX")"
printf 'SOLAR_API_KEY=%s\n' "$K" > "$T"
chmod 600 "$T" && mv "$T" "$F" && sync
unset K K2
echo "Saved to $F (mode 600). Nothing was displayed and no request was made."
ls -l "$F" | awk '{print $1, $5" bytes"}'
