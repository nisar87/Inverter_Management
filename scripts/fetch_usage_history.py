#!/usr/bin/env python3
"""Read-only: download the daily usage history from the owner's Smart Solar usage page and store it privately.
The page limits a request to 60 days, so this walks back in 60-day steps with a pause between requests.
The inverter page id is read from a private file (never from the command line, never printed, never committed).
Output: <private dir>/usage_daily.jsonl, one line per day, newest run wins. Run:  python3 fetch_usage_history.py [from_date] [to_date]
"""
import http.cookiejar, json, os, re, sys, time, urllib.parse, urllib.request
from datetime import date, timedelta

D = os.environ.get("SOLAR_PRIVATE_DIR", os.path.expanduser("~/solar-master-private"))
BASE = "https://smartsolar.net.pk"
ID = open(os.path.join(D, "solar_page_id.txt")).read().strip()
if not re.fullmatch(r"[0-9A-Za-z]{6,40}", ID):
    sys.exit("The saved page id looks wrong.")
jar = http.cookiejar.CookieJar()
op = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(jar))
op.addheaders = [("User-Agent", "SolarMasterHistory/1.0 (owner, read-only)")]
op.open(f"{BASE}/{ID}", timeout=30).read()          # opens a session, exactly like the page does

def window(a, b):
    body = urllib.parse.urlencode({"dev_u_custom": f"{a}_{b}", "usage_time": "5", "dev_id": ID, "inverter_data": "usage"}).encode()
    t = op.open(urllib.request.Request(f"{BASE}/inverter-data.php", data=body), timeout=30).read().decode("utf-8", "replace")
    xm = re.search(r"xAxis:\s*\{[\s\S]*?data:\s*\[([^\]]*)\]", t)
    days = [x.strip(" '\"") for x in xm.group(1).split(",") if x.strip(" '\"")] if xm else []
    rows = {d: {} for d in days}
    for name, arr in re.findall(r"name:\s*'([^']+)',\s*type:\s*'line',\s*data:\s*\[([^\]]*)\]", t):
        vals = [x.strip(" '\"") for x in arr.split(",")]
        for d, v in zip(days, vals):
            try: rows[d][name] = float(v)
            except ValueError: pass
    return rows

end = date.fromisoformat(sys.argv[2]) if len(sys.argv) > 2 else date.today()
stop = date.fromisoformat(sys.argv[1]) if len(sys.argv) > 1 else date(2022, 1, 1)
out, empty = {}, 0
while end >= stop and empty < 2:
    start = max(stop, end - timedelta(days=59))
    r = window(start.isoformat(), end.isoformat())
    if r: out.update(r); empty = 0
    else: empty += 1
    print(f"{start}..{end}: {len(r)} days", flush=True)
    end = start - timedelta(days=1)
    time.sleep(1.5)
path = os.path.join(D, "usage_daily.jsonl")
old = {}
if os.path.exists(path):
    for line in open(path):
        try: j = json.loads(line); old[j["day"]] = j
        except Exception: pass
for d, v in out.items(): old[d] = {"day": d, **v}
tmp = path + ".tmp"
fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
with os.fdopen(fd, "w") as f:
    for d in sorted(old): f.write(json.dumps(old[d]) + "\n")
os.replace(tmp, path)
print(f"Saved {len(old)} days to {path} (mode 600)")
