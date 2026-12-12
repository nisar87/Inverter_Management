#!/bin/bash
# Unlocks the daily backup on the server. Run this ON the server. You type the vault key; nothing is shown on screen.
# The key goes only to this machine's own server (127.0.0.1), is never saved in a file, and never put on the command line.
set -u
PORT="${PORT:-8443}"
read -r -s -p "Vault key (typing is hidden): " KEY; echo
[ -z "$KEY" ] && { echo "Nothing typed. Stopped."; exit 1; }
RES=$(printf '{"recovery":"%s"}' "$KEY" | curl -sk -o /dev/null -w '%{http_code}' -X POST \
  -H 'Content-Type: application/json' --data-binary @- "https://127.0.0.1:${PORT}/local/backup-unlock")
unset KEY
case "$RES" in
  200) echo "Unlocked. The daily backup can run now (it forgets the key if the server restarts).";;
  403) echo "That key did not open the vault. Nothing changed.";;
  404) echo "Backup is not switched on in the server settings (BACKUP_ENABLED).";;
  *)   echo "Server did not answer as expected (code $RES). Is the service running?";;
esac
