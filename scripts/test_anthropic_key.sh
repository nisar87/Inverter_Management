#!/usr/bin/env bash
# One tiny owner-approved test request (a few tokens, well under 1 US cent). Never prints the key. No retries.
set -u
F="${SOLAR_PRIVATE_DIR:-$HOME/solar-master-private}/anthropic.env"
[ -r "$F" ] || { echo "No saved key file."; exit 1; }
K="$(sed -n 's/^ANTHROPIC_API_KEY=//p' "$F" | head -n1)"
BODY='{"model":"claude-haiku-5-5","max_tokens":20,"messages":[{"role":"user","content":"Reply with the single word: OK"}]}'
OUT="$(mktemp)"; chmod 600 "$OUT"
CODE="$(curl -sS -m 30 -o "$OUT" -w '%{http_code}' https://api.anthropic.com/v1/messages \
  -H "x-api-key: $K" -H "anthropic-version: 2023-06-01" -H "content-type: application/json" -d "$BODY" 2>&1)"
unset K
echo "HTTP status: $CODE"
python3 - "$OUT" <<'PY'
import json,sys
try:
    d=json.load(open(sys.argv[1]))
except Exception as e:
    print("Could not read the reply."); sys.exit()
if d.get("type")=="error":
    e=d.get("error",{}); print("ERROR:",e.get("type"),"-",e.get("message","")[:160])
else:
    t="".join(b.get("text","") for b in d.get("content",[]))
    u=d.get("usage",{})
    print("Claude replied:",t.strip()[:60]); print("Model:",d.get("model")); print("Tokens used: in",u.get("input_tokens"),"out",u.get("output_tokens"))
PY
rm -f "$OUT"
