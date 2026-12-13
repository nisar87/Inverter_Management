#!/usr/bin/env python3
"""Release-gate walk: uses the app like a person, on a running emulator, against the REAL server + fake vendor.
usage: walk.py <stack-dir> <shots-dir> [home-minutes]
Reads the screen with `uiautomator dump`, taps what a person would tap, takes a screenshot at every step.
Hard failures end in exit code 1. Anything the walk could not find is listed as NOT CHECKED (never silently passed)."""
import json, os, re, subprocess, sys, time, xml.etree.ElementTree as ET

PKG = "pk.nisar.solarmaster"
stack = sys.argv[1]; shots = sys.argv[2]; home_min = float(sys.argv[3]) if len(sys.argv) > 3 else 10
os.makedirs(shots, exist_ok=True)
st = json.load(open(os.path.join(stack, "stack.json")))
link = open(os.path.join(stack, "link.txt")).read().strip()
fails, notchecked, step_no = [], [], [0]
DENY = re.compile(r"delete|remove|reset|revoke|sign out|log ?out|forget|clear|erase|wipe|approve|enable|turn on|switch|command|breaker|"
                  r"backup now|restore|rotate|take ?over|send|stop|uninstall|unlink|leave|replace|pair|share|export|buy|pay|apply", re.I)
BAD = re.compile(r"something went wrong|exception|unexpected error|isn't responding|has stopped|keeps stopping|not found|null pointer|stack trace", re.I)

def sh(*a, check=False, inp=None):
    return subprocess.run(["adb", *a], capture_output=True, text=True, input=inp, check=check).stdout

def fail(m): print("FAIL:", m, flush=True); fails.append(m)
def note(m): print("NOT CHECKED:", m, flush=True); notchecked.append(m)
def ok(m): print("ok:", m, flush=True)

def shot(name):
    step_no[0] += 1
    fn = os.path.join(shots, f"{step_no[0]:02d}_{re.sub(r'[^A-Za-z0-9]+', '_', name)[:40]}.png")
    with open(fn, "wb") as f:
        f.write(subprocess.run(["adb", "exec-out", "screencap", "-p"], capture_output=True).stdout)
    return fn

def dump():
    for _ in range(3):
        sh("shell", "uiautomator", "dump", "/sdcard/ui.xml")
        x = sh("exec-out", "cat", "/sdcard/ui.xml")
        try:
            root = ET.fromstring(x)
        except Exception:
            time.sleep(1); continue
        nodes = []
        for n in root.iter("node"):
            m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", n.get("bounds", ""))
            if not m: continue
            l, t, r, b = map(int, m.groups())
            nodes.append(dict(text=n.get("text", ""), desc=n.get("content-desc", ""), cls=n.get("class", ""), click=n.get("clickable") == "true", checkable=n.get("checkable") == "true", checked=n.get("checked") == "true", enabled=n.get("enabled") == "true",
                              edit="EditText" in n.get("class", ""), box=(l, t, r, b), c=((l + r) // 2, (t + b) // 2), pkg=n.get("package", "")))
        return nodes
    return []

def label(n): return (n["text"] or n["desc"]).strip()
def alltext(nodes): return " | ".join(label(n) for n in nodes if label(n))
def tap(n): sh("shell", "input", "tap", str(n["c"][0]), str(n["c"][1])); time.sleep(1.2)
def find(nodes, pat, exact=False):
    for n in nodes:
        t = label(n)
        if t and (t.lower() == pat.lower() if exact else re.search(pat, t, re.I)): return n
    return None
def start(**extra):
    sh("shell", "am", "force-stop", PKG)
    args = ["shell", "am", "start", "-n", f"{PKG}/.MainActivity"]
    for k, v in extra.items():
        args += (["--ez", k, "true" if v else "false"] if isinstance(v, bool) else ["--ei", k, str(v)])
    sh(*args); time.sleep(4)
def checks(nodes, where):
    if not nodes: return fail(f"{where}: screen could not be read")
    if not any(n["pkg"] == PKG for n in nodes): fail(f"{where}: the app is not on screen (crash?): {alltext(nodes)[:120]}")
    m = BAD.search(alltext(nodes))
    if m: fail(f"{where}: error text on screen: '{m.group(0)}'")
    if len([n for n in nodes if label(n)]) < 2: fail(f"{where}: screen looks blank")

# ---- 0. set up the phone like a real one: reachable only through the logging proxy, no vendor access
sh("shell", "settings", "put", "global", "http_proxy", f"10.0.2.2:{st['proxyPort']}")
sh("shell", "pm", "grant", PKG, "android.permission.POST_NOTIFICATIONS")
sh("logcat", "-c")
start()
checks(dump(), "first start"); shot("first_start")

# ---- 1. join the server the way the owner does: open the pairing link, tick the fingerprint box, press Join
sh("shell", "am", "start", "-a", "android.intent.action.VIEW", "-d", f"'{link}'"); time.sleep(4)
nodes = dump(); shot("pairing")
def ticked(nodes):
    return any(n["checkable"] and n["checked"] for n in nodes)
for attempt in range(4):
    nodes = dump()
    if ticked(nodes): break
    cb = next((n for n in nodes if n["checkable"]), None)
    lab = find(nodes, r"matches the fingerprint")
    print("  tick attempt", attempt, "checkbox node:", cb and (cb["cls"], cb["box"]), "label:", lab and lab["box"], flush=True)
    if cb: tap(cb)
    elif lab: sh("shell", "input", "tap", str(max(lab["box"][0] - 80, 20)), str(lab["c"][1])); time.sleep(1.2); break   # the box sits left of its words; once only (it toggles)
    else: break
nodes = dump(); shot("fingerprint_ticked")
if not ticked(nodes): note("could not confirm the fingerprint box is ticked (screen reader state not exposed); see the screenshot")
join = find(nodes, "Join", exact=True)
if join: tap(join)
time.sleep(5); nodes = dump(); shot("after_join")
if find(nodes, r"Joined"): ok("phone joined the server")
else: fail("pairing: 'Joined.' never appeared: " + alltext(nodes)[:200])

# ---- 2. Home soak: numbers must arrive and then never go back to dashes while the server is healthy
start(tab=0)
seen_numbers, reverts, samples, t0, lastshot = False, 0, 0, time.time(), 0
numpat = re.compile(r"^\d[\d,.]*\s?(W|%|kW)$")
while time.time() - t0 < home_min * 60:
    nodes = dump(); samples += 1
    has = any(numpat.match(label(n)) for n in nodes)
    attention = find(nodes, r"Needs attention")
    if has: seen_numbers = True
    elif seen_numbers or time.time() - t0 > 60: reverts += 1; shot("home_no_numbers"); print("  home without numbers at", int(time.time() - t0), "s:", alltext(nodes)[:200], flush=True)
    if attention and time.time() - t0 > 60: reverts += 1; print("  'Needs attention' at", int(time.time() - t0), "s", flush=True)
    if time.time() - lastshot > 60: shot(f"home_{int(time.time() - t0)}s"); lastshot = time.time()
    if reverts > 3: break
    time.sleep(5)
if not seen_numbers: fail("home: numbers never appeared")
elif reverts: fail(f"home: numbers went missing or 'Needs attention' showed {reverts} times in {samples} looks")
else: ok(f"home kept its numbers for {home_min} min ({samples} looks)")

# ---- 3. crawl: every tab, every visible control (except the dangerous-sounding ones), screenshot each
TABS = ["Home", "Live", "Energy", "Activity"]
visited = set()
def crawl_screen(tag):
    nodes = dump(); checks(nodes, tag); shot(tag)
    for n in nodes:
        t = label(n)
        if not n["click"] or not t or len(t) > 40 or n["pkg"] != PKG: continue
        if t in TABS or DENY.search(t) or (tag, t) in visited: continue
        if n["box"][1] < 120: continue           # status bar
        visited.add((tag, t))
        tap(n)
        sub = dump(); checks(sub, f"{tag} > {t}"); shot(f"{tag}_{t}")
        if not any(n2["pkg"] == PKG for n2 in sub): start(); return
        # go back to the screen we came from if the tap opened another page
        if label(find(sub, re.escape(t)) or {"text": ""}) == "" or alltext(sub) != alltext(nodes):
            sh("shell", "input", "keyevent", "KEYCODE_BACK"); time.sleep(1)
            if not any(n2["pkg"] == PKG for n2 in dump()): start(tab=TABS.index(tag.split("_")[0]) if tag.split("_")[0] in TABS else 0)
for tab in TABS:
    nodes = dump()
    tabnode = find(nodes, tab, exact=True)
    if not tabnode: start(); nodes = dump(); tabnode = find(nodes, tab, exact=True)
    if not tabnode: note(f"tab '{tab}' not found"); continue
    tap(tabnode); crawl_screen(tab)
ok(f"crawled {len(visited)} controls")

# ---- 4. graph ranges: tapping 1 hour / 6 hours / 24 hours must change the picture
def chart_ranges():
    for tab in ("Energy", "Live", "Home"):
        nodes = dump(); tn = find(nodes, tab, exact=True)
        if tn: tap(tn)
        nodes = dump()
        chips = [find(nodes, p) for p in (r"^(30 ?min|1 hour|1 ?h)", r"^6 hours?|^6 ?h", r"^24 hours?|^24 ?h")]
        if all(chips):
            files = []
            for c, nm in zip(chips, ("1h", "6h", "24h")):
                tap(c); time.sleep(2); files.append(shot(f"chart_{tab}_{nm}"))
            try:
                from PIL import Image, ImageChops
                def diff(a, b):
                    A, B = Image.open(a).convert("L"), Image.open(b).convert("L"); h = A.size[1]
                    box = (0, int(h * .12), A.size[0], int(h * .9))
                    d = ImageChops.difference(A.crop(box), B.crop(box)).point(lambda v: 255 if v > 24 else 0)
                    return sum(1 for v in d.getdata() if v) / (d.size[0] * d.size[1])
                d1, d2 = diff(files[0], files[1]), diff(files[1], files[2])
                if d1 < 0.002 or d2 < 0.002: fail(f"{tab}: graph did not change between ranges (diff {d1:.4f}, {d2:.4f})")
                else: ok(f"{tab}: graph changes with the range ({d1:.3f}, {d2:.3f})")
            except ImportError:
                note("Pillow missing: graph change not measured")
            return True
    return False
if not chart_ranges(): note("no 1 hour / 6 hours / 24 hours buttons found on Energy, Live or Home")

# ---- 5. weather location typed like the owner (town centre only, never his exact point)
def weather():
    nodes = dump(); en = find(nodes, "Energy", exact=True)
    if en: tap(en)
    for name in ("Outlook", "Forecast"):
        nodes = dump(); n = find(nodes, name)
        if n: tap(n)
    nodes = dump(); shot("forecast")
    edits = [n for n in nodes if n["edit"]]
    if not edits: return False
    for e, val in zip(edits[:2], ("33.57", "72.65")):
        tap(e); sh("shell", "input", "keyevent", "KEYCODE_MOVE_END")
        for _ in range(12): sh("shell", "input", "keyevent", "KEYCODE_DEL")
        sh("shell", "input", "text", val)
    sh("shell", "input", "keyevent", "KEYCODE_BACK"); time.sleep(1)
    nodes = dump(); sv = find(nodes, r"^(Save|Use|Set|Apply|OK)")
    if sv: tap(sv)
    time.sleep(3); nodes = dump(); checks(nodes, "forecast after location"); shot("forecast_after_location")
    return True
if weather(): ok("weather location typed and screen still fine")
else: note("weather location fields not found on the Forecast screen")

# ---- 6. after the walk: crashes, ANRs, and who the phone talked to
log = sh("logcat", "-d")
if re.search(r"FATAL EXCEPTION[\s\S]{0,300}" + re.escape(PKG), log): fail("the app crashed during the walk (logcat)")
if f"ANR in {PKG}" in log: fail("the app stopped responding (ANR)")
if not sh("shell", "pidof", PKG).strip(): fail("the app is not running at the end")
hosts = {json.loads(l)["host"] for l in open(os.path.join(stack, "proxy.log")) if l.strip()} if os.path.exists(os.path.join(stack, "proxy.log")) else set()
print("hosts the phone tried (others are Android/Google background noise):", sorted(hosts) or "none through the proxy", flush=True)
if "10.0.2.2" not in hosts: note("phone traffic to the server was not seen by the proxy")
bad = [h for h in hosts if "smartsolar" in h]
if bad: fail("the phone tried to reach other hosts directly: " + ", ".join(sorted(bad)))
else: ok("phone never asked the vendor (smartsolar) itself")
if not hosts: note("proxy saw no traffic (phone may bypass the proxy): direct vendor calls not proven")
vlog = json.loads(subprocess.run(["curl", "-s", f"http://127.0.0.1:{st['vendorPort']}/__log"], capture_output=True, text=True).stdout)["log"]
if any(e["unexpected"] for e in vlog): fail("something other than a status read reached the vendor")
if any(e["remote"] not in ("127.0.0.1", "::ffff:127.0.0.1") for e in vlog): fail("vendor was asked from outside the server machine")
sh("shell", "settings", "put", "global", "http_proxy", ":0")

print("\n==== WALK SUMMARY ====")
print("failures:", len(fails)); [print(" -", f) for f in fails]
print("not checked:", len(notchecked)); [print(" -", f) for f in notchecked]
sys.exit(1 if fails else 0)
