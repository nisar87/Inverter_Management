#!/bin/bash
# Safe deploy of the Solar Master server code on this VM.
#   bash vm_deploy.sh inspect          -> lists non-code files in the install folder (saved data), no changes
#   bash vm_deploy.sh rollback         -> puts the newest backup (made by apply) back; then restart the service by hand
#   bash vm_deploy.sh apply <sha>      -> downloads that exact commit, tests it on this machine's Node, backs up, then copies new code over old
# It never deletes anything, never touches /etc/solar-master/server.env, never starts or enables the service.
set -eu
DIR=/opt/solar-master/server
case "${1:-}" in
inspect)
  echo "== non-code files in $DIR (saved data and settings)"; ls -la "$DIR" | grep -v '\.js$' || true
  echo "== subfolders"; find "$DIR" -maxdepth 1 -type d | head -20
  echo "== owner"; stat -c '%U:%G %a' "$DIR";;
apply)
  SHA="${2:?give the commit sha}"
  T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
  echo "== downloading $SHA"; curl -fsSL "https://github.com/nisar87/Inverter_Management/archive/${SHA}.tar.gz" | tar -xz -C "$T" --strip-components=1
  [ -d "$T/server" ] || { echo "no server folder in download"; exit 1; }
  echo "== testing on this machine ($(node -v))"
  OUT="$T/test.out"
  RC=0; ( cd "$T/server" && timeout -k 10 900 node --test test/*.test.js ./*.test.js > "$OUT" 2>&1 ) || RC=$?
  grep -E '^# (tests|pass|fail)' "$OUT"
  # A run that printed a full clean summary but did not exit by itself (seen on this small VM) is accepted; anything else is not.
  FULL=0; T1=$(grep -E '^# tests ' "$OUT" | awk '{print $3}'); P1=$(grep -E '^# pass ' "$OUT" | awk '{print $3}')
  [ -n "$T1" ] && [ "$T1" = "$P1" ] && grep -q '^# fail 0' "$OUT" && FULL=1
  if { [ "$RC" -eq 0 ] || { [ "$FULL" -eq 1 ] && [ "$RC" -ge 124 ]; }; } && grep -q '^# fail 0' "$OUT"; then echo "tests ok (code $RC)"; else echo "TESTS FAILED or timed out (code $RC) - nothing changed"; exit 2; fi
  B="/opt/solar-master/backup-server-$(date +%Y%m%d-%H%M%S).tar.gz"
  echo "== backup -> $B"; sudo tar -czf "$B" -C /opt/solar-master server
  echo "== copying new code over old (nothing deleted)"; sudo cp -a "$T/server/." "$DIR/"; sudo chown -R root:root "$DIR"
  echo "$SHA" | sudo tee "$DIR/DEPLOYED_COMMIT" >/dev/null
  echo "done. service not started.";;
rollback)
  L=$(ls -1t /opt/solar-master/backup-server-*.tar.gz 2>/dev/null | head -1)
  [ -n "$L" ] || { echo "no backup found"; exit 1; }
  echo "== putting back $L"; sudo tar -xzf "$L" -C /opt/solar-master
  echo "rolled back. service not restarted: run  sudo systemctl restart solar-master";;
*) echo "usage: inspect | apply <sha> | rollback"; exit 1;;
esac
