#!/usr/bin/env bash
# One owner-approved status request to the Smart Solar provider. Never prints the key. No retries.
set -u
F="${SOLAR_PRIVATE_DIR:-$HOME/solar-master-private}/solar.env"
[ -r "$F" ] || { echo "No saved key file."; exit 1; }
K="$(sed -n 's/^SOLAR_API_KEY=//p' "$F" | head -n1)"
OUT="$(mktemp)"; chmod 600 "$OUT"
CODE="$(curl -sS -m 20 -o "$OUT" -w '%{http_code}' -H "X-API-KEY: $K" -H "Accept: application/json" https://smartsolar.net.pk/api/inverter/status.php 2>&1)"
unset K
echo "HTTP status: $CODE"
python3 - "$OUT" <<'PY'
import json,sys
try: d=json.load(open(sys.argv[1]))
except Exception: print("Reply was not readable data."); sys.exit()
x=d.get("data") if isinstance(d,dict) else None
if not isinstance(x,dict): print("No data in reply. Keys:",list(d.keys())[:6] if isinstance(d,dict) else type(d).__name__); sys.exit()
for k in ("PV_Watt","Output_Load_W","Batt_Status","Grid_Volt","Batt_Volt"):
    if k in x: print(k,"=",x[k])
print("Fields returned:",len(x))
PY
rm -f "$OUT"
