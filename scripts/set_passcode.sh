#!/bin/bash
# YOU type your own app passcode here (hidden). Only its scrambled hash is saved into the server settings file.
# Run on the server: bash set_passcode.sh      Needs the server code already deployed.
set -eu
ENV=/etc/solar-master/server.env
read -r -s -p "Choose your app passcode (6 or more characters, hidden): " P; echo
[ "${#P}" -ge 6 ] || { echo "Too short. Nothing changed."; exit 1; }
H=$(cd /opt/solar-master/server && printf '%s' "$P" | node -e 'const {hashPasscode}=require("./auth");let s="";process.stdin.on("data",d=>s+=d).on("end",()=>console.log(hashPasscode(s)))' | tail -n1); unset P
case "$H" in *[!A-Za-z0-9:\$/+=._-]*|"") echo "Could not make a hash. Nothing changed."; exit 1;; esac
sudo sed -i '/^PASSCODE_HASH=/d' "$ENV"
printf 'PASSCODE_HASH=%s\n' "$H" | sudo tee -a "$ENV" >/dev/null
sudo chown solar-master:solar-master "$ENV"; sudo chmod 600 "$ENV"
echo "Saved. (Only the hash is stored; the passcode is not.)"
