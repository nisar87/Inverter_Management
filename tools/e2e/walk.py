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

def _dump():
    for _ in range(3):
        sh("shell", "uiautomator", "dump", "/sdcard/ui.xml")
        x = sh("exec-out", "cat", "/sdcard/ui.xml")
        try:
            root = ET.fromstring(x)
        except Exception:
            time.sleep(1); continue
        nodes = []
        def walk(el):
            texts = []
            for ch in el.findall("node"):
                texts += walk(ch)
            m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", el.get("bounds", ""))
            own = (el.get("text", "") or el.get("content-desc", "")).strip()
            if m:
                l, t, r, b = map(int, m.groups())
                click = el.get("clickable") == "true"
                lab = own or (texts[0] if click and texts else "")
                nodes.append(dict(text=lab, desc="", cls=el.get("class", ""), click=click, checkable=el.get("checkable") == "true", checked=el.get("checked") == "true",
                                  enabled=el.get("enabled") == "true", edit="EditText" in el.get("class", ""), box=(l, t, r, b), c=((l + r) // 2, (t + b) // 2), pkg=el.get("package", "")))
            return ([own] if own else []) + texts
        walk(root)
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
_DLG = re.compile(r"(Pixel Launcher|System UI) isn't responding")
def dump():
    """Read the screen. The emulator's own launcher / System UI sometimes freezes on a slow CI machine and shows a 'Wait' dialog.
    That is not the app: press Wait for exactly those two system dialogs (an ANR of the Solar Master app itself is never dismissed)."""
    nodes = _dump()
    for _ in range(4):
        txt = " | ".join(label(n) for n in nodes if label(n))
        if not _DLG.search(txt): break
        w = next((n for n in nodes if label(n).lower() == "wait"), None)
        if not w: break
        sh("shell", "input", "tap", str(w["c"][0]), str(w["c"][1])); time.sleep(2)
        print("note: dismissed an emulator launcher/system dialog (not the app)", flush=True)
        nodes = _dump()
    return nodes
def dismiss_emulator_dialog(): dump()

def start(**extra):
    sh("shell", "am", "force-stop", PKG)
    args = ["shell", "am", "start", "-n", f"{PKG}/.MainActivity"]
    for k, v in extra.items():
        args += (["--ez", k, "true" if v else "false"] if isinstance(v, bool) else ["--ei", k, str(v)])
    sh(*args); time.sleep(4)
    dismiss_emulator_dialog()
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
if find(nodes, r"Joined|All good|Needs attention|App settings"): ok("phone joined the server")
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
visited = set(); typed_weather = []
def nav_visible(nodes): return all(find(nodes, t, exact=True) for t in TABS)
def maybe_type_weather(nodes, where):
    edits = [n for n in nodes if n["edit"] and re.search(r"lat|lon|location|weather|city|place", label(n), re.I)]
    for e, val in zip(edits[:2], ("33.57", "72.65")):
        tap(e); sh("shell", "input", "keyevent", "KEYCODE_MOVE_END")
        for _ in range(14): sh("shell", "input", "keyevent", "KEYCODE_DEL")
        sh("shell", "input", "text", val); typed_weather.append(where)
    if edits: sh("shell", "input", "keyevent", "KEYCODE_BACK"); time.sleep(1); shot(f"weather_typed_{where}")
def eligible(nodes, tab):
    for n in nodes:
        t = label(n)
        if not n["click"] or not t or len(t) > 40 or n["pkg"] != PKG: continue
        if t in TABS or DENY.search(t) or (tab, t) in visited or n["box"][1] < 120 or n["box"][3] > 2100 and nav_visible(nodes): continue
        return n, t
    return None, None
def crawl_tab(tab):
    for step in range(30):
        nodes = dump(); checks(nodes, tab)
        n, t = eligible(nodes, tab)
        if n is None:
            # nothing new on screen: scroll once or twice to reach the controls below the fold
            if step % 1 == 0 and sum(1 for k in visited if k[0] == tab) >= 0:
                sh("shell", "input", "swipe", "540", "1800", "540", "700", "350"); time.sleep(1)
                nodes2 = dump(); n, t = eligible(nodes2, tab)
                if n is None: break
            else: break
        visited.add((tab, t))
        tap(n)
        sub = dump(); checks(sub, f"{tab} > {t}"); shot(f"{tab}_{t}"); maybe_type_weather(sub, tab)
        if not any(x["pkg"] == PKG for x in sub): start(); return
        if not nav_visible(sub):                       # a full page or a dialog opened: step back out of it
            sh("shell", "input", "keyevent", "KEYCODE_BACK"); time.sleep(1)
            if not any(x["pkg"] == PKG for x in dump()): start()
for tab in TABS:
    nodes = dump(); tn = find(nodes, tab, exact=True)
    if not tn: start(); nodes = dump(); tn = find(nodes, tab, exact=True)
    if not tn: note(f"tab '{tab}' not found"); continue
    tap(tn); crawl_tab(tab)
ok(f"crawled {len(visited)} controls on {len(TABS)} tabs")
if typed_weather: ok("weather location typed on: " + ", ".join(sorted(set(typed_weather))))
else: note("no weather-location field found on any screen the crawl visited (the Forecast screen says it needs no setup on the phone)")

# ---- 4. graph ranges: tapping 1 hour / 6 hours / 24 hours must change the picture
def chart_ranges():
    for tab in ("Energy", "Live", "Home"):
        start(tab={"Energy": 1, "Live": 3, "Home": 0}[tab])   # fresh start on that tab: the crawl may have left a dialog open
        for _ in range(3): sh("shell", "input", "swipe", "540", "700", "540", "1900", "300"); time.sleep(0.5)   # back to the top
        for _ in range(4):
            nodes = dump()
            chips = [find(nodes, p) for p in (r"^(30 ?min|1 hour|1 ?h)$", r"^6 hours?$|^6 ?h$", r"^(24 hours?|24 ?h|Last day)$")]
            if all(chips): break
            print("  chips on", tab, [bool(c) for c in chips], "clickable labels:", [label(n) for n in nodes if n["click"] and label(n)][:14], flush=True)
            sh("shell", "input", "swipe", "540", "1800", "540", "700", "350"); time.sleep(1)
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
                # A fresh test stack holds only minutes of history, so 1 h and 6 h can honestly look alike (only the axis labels differ).
                # The ranges are broken only when NO tap changes the picture at all.
                if d1 < 0.002 and d2 < 0.002: fail(f"{tab}: graph did not change between ranges (diff {d1:.4f}, {d2:.4f})")
                else: ok(f"{tab}: graph changes with the range ({d1:.3f}, {d2:.3f})")
            except ImportError:
                note("Pillow missing: graph change not measured")
            return True
    return False
if not chart_ranges(): note("no 1 hour / 6 hours / 24 hours buttons found on Energy, Live or Home")

# ---- 5. warnings on a LINKED phone: the phone gets its reading from the server only, and must still raise the warning
# (this is the path that used to be dead: a linked phone never evaluated alerts). Needs notifications allowed (granted in step 0).
def vendor_mode(mode):
    subprocess.run(["curl", "-s", "-X", "POST", "-d", json.dumps({"mode": mode}), f"http://127.0.0.1:{st['vendorPort']}/__mode"], capture_output=True, text=True)

def notified(pat):
    out = sh("shell", "dumpsys", "notification", "--noredact")
    return re.search(pat, out, re.I) is not None

def expect_warning(mode, pat, what, wait_s=75):
    start(); time.sleep(3)
    vendor_mode(mode)
    t0 = time.time()
    while time.time() - t0 < wait_s:
        if notified(pat): ok(f"linked phone raised the warning: {what} (after {int(time.time()-t0)} s)"); shot("warning_" + mode); break
        time.sleep(5)
    else:
        shot("warning_missing_" + mode); fail(f"linked phone did NOT raise the warning '{what}' within {wait_s} s from the server's reading")
    vendor_mode("normal")

try:
    if sh("shell", "dumpsys", "package", PKG).find("android.permission.POST_NOTIFICATIONS: granted=true") < 0:
        note("notifications are not allowed on this emulator: linked-phone warnings not checked")
    else:
        expect_warning("overload", r"Load is very high", "load near capacity")
        expect_warning("fault", r"Inverter reports", "inverter fault")
except Exception as e:
    fail(f"warning check could not run: {e}")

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
