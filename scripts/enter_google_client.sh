#!/usr/bin/env bash
# Owner-only helper: type the Google OAuth client id and client secret on the SERVER. Nothing is echoed, printed, logged or put on a command line.
# It only STORES them (file mode 0600) in google.env. It makes no request.
set -u
umask 077
D="${SOLAR_PRIVATE_DIR:-$HOME/solar-master-private}"
mkdir -p "$D" && chmod 700 "$D"
F="$D/google.env"
if [ -e "$F" ]; then echo "A saved Google client already exists. Delete it yourself first if you want to replace it."; exit 1; fi
read -r -s -p "Google OAuth client id (nothing will show as you type): " ID; echo
read -r -s -p "Google OAuth client secret (nothing will show): " SECRET; echo
read -r -s -p "Type the client secret again to confirm: " SECRET2; echo
if [ "$SECRET" != "$SECRET2" ]; then echo "The two secret entries did not match. Nothing saved."; exit 1; fi
if ! [[ "$ID" =~ ^[[:graph:]]{10,200}$ ]] || ! [[ "$SECRET" =~ ^[[:graph:]]{10,200}$ ]]; then echo "That does not look right (no spaces, at least 10 characters each). Nothing saved."; exit 1; fi
T="$(mktemp "$D/.tmp.XXXXXX")"
printf 'GOOGLE_CLIENT_ID=%s\nGOOGLE_CLIENT_SECRET=%s\n' "$ID" "$SECRET" > "$T"
chmod 600 "$T" && mv "$T" "$F" && sync
unset ID SECRET SECRET2
echo "Saved to $F (mode 600). Nothing was displayed and no request was made."
ls -l "$F" | awk '{print $1, $5" bytes"}'
