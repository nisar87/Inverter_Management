#!/bin/bash
# Safe deploy of the Solar Master server code on this VM.
#   bash vm_deploy.sh inspect          -> lists non-code files in the install folder (saved data), no changes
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
  ( cd "$T/server" && node --test test/*.test.js ./*.test.js 2>&1 | grep -E '^# (tests|pass|fail)' )
  if ( cd "$T/server" && node --test test/*.test.js ./*.test.js 2>&1 | grep -q '^# fail 0' ); then echo "tests ok"; else echo "TESTS FAILED - nothing changed"; exit 2; fi
  B="/opt/solar-master/backup-server-$(date +%Y%m%d-%H%M%S).tar.gz"
  echo "== backup -> $B"; sudo tar -czf "$B" -C /opt/solar-master server
  echo "== copying new code over old (nothing deleted)"; sudo cp -a "$T/server/." "$DIR/"; sudo chown -R solar-master:solar-master "$DIR"
  echo "$SHA" | sudo tee "$DIR/DEPLOYED_COMMIT" >/dev/null
  echo "done. service not started.";;
*) echo "usage: inspect | apply <sha>"; exit 1;;
esac
