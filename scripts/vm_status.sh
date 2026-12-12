#!/bin/bash
# Prints NON-SECRET facts about the Solar Master server on this VM. Never prints values from server.env, only the setting NAMES.
echo "== service"; systemctl is-active solar-master 2>&1; systemctl is-enabled solar-master 2>&1
echo "== unit"; systemctl cat solar-master 2>/dev/null | grep -E '^(ExecStart|WorkingDirectory|User|EnvironmentFile)' 
echo "== env names"; sudo sed -E 's/=.*/=<hidden>/' /etc/solar-master/server.env 2>&1 | grep -v '^#' | tr '\n' ' '; echo
echo "== code"; D=$(systemctl cat solar-master 2>/dev/null | sed -n 's/^WorkingDirectory=//p'); echo "$D"; cd "$D" 2>/dev/null && (git log --oneline -1 2>/dev/null || ls | head -5)
echo "== node"; node -v
echo "== private dir"; ls -la ~/solar-master-private 2>&1 | awk '{print $1,$5,$9}' | tail -n +2
echo "== listen"; ss -ltn 2>/dev/null | grep -E ':8443|:8080' || echo "nothing on 8443/8080"
