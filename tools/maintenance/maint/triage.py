"""M03: the persistent issue ledger and the maintenance schedule.

ledger/issues.json maps a problem fingerprint (category, code, exception type, first app frame — the same key the phone computes)
to its history. The maintenance agent reads ledger/queue.md, works only on issues in state NEW or RECURRING, and records what it did
with `record`. An issue it has already investigated is never picked up again unless it comes back after a fix (RECURRING); two
failed fix attempts move it to NEEDS_OWNER, so the agent does not loop on a problem it cannot solve.

States: NEW -> INVESTIGATING -> FIX_PROPOSED (PR) -> FIXED (released build) ; FIXED + seen again on a build >= the fix -> RECURRING ;
NEEDS_OWNER (protected area, repeated failure or not reproducible) ; IGNORED (owner decision: expected behaviour).

Schedule: every 6 hours for the first 15 days of actual use (from the first diagnostic line ever received); after that once a day,
unless an unresolved ERROR/CRITICAL issue was seen in the last 3 days or any issue is RECURRING, which keeps the 6-hour rhythm.
"""
import glob, json, os, sys, time

DAY = 86_400_000
LEVELS = {"INFO": 0, "WARN": 1, "ERROR": 2, "CRITICAL": 3}
OPEN = {"NEW", "RECURRING"}
UNRESOLVED = {"NEW", "RECURRING", "INVESTIGATING", "FIX_PROPOSED", "NEEDS_OWNER"}
MAX_ATTEMPTS = 2


def load(path, default):
    if not os.path.exists(path):
        return default
    with open(path) as f:
        return json.load(f)


def save(path, obj):
    tmp = path + ".tmp"
    with open(tmp, "w") as f:
        json.dump(obj, f, indent=1, sort_keys=True)
    os.replace(tmp, path)


def lines(root):
    for p in sorted(glob.glob(os.path.join(root, "diagnostics", "*.jsonl"))):
        with open(p, encoding="utf-8") as f:
            for raw in f:
                try:
                    yield json.loads(raw)
                except ValueError:
                    continue


def update(root, now_ms=None):
    """Folds every stored line into the ledger. Idempotent: counts are recomputed from the lines, history is kept."""
    now_ms = now_ms or int(time.time() * 1000)
    ledger_path = os.path.join(root, "ledger", "issues.json")
    ledger = load(ledger_path, {"issues": {}, "firstSeen": None})
    issues = ledger["issues"]
    agg = {}
    first = ledger.get("firstSeen")
    for o in lines(root):
        if o.get("code") in ("start", "installed", "suppressed") or o.get("level") == "INFO":
            ts = o.get("ts")
            if ts and (first is None or ts < first):
                first = ts
            continue
        fp = o.get("fp") or "?"
        a = agg.setdefault(fp, {"count": 0, "first": o["ts"], "last": o["ts"], "builds": set(), "level": "INFO", "phones": set()})
        a["count"] += 1
        a["first"] = min(a["first"], o["ts"]); a["last"] = max(a["last"], o["ts"])
        if o.get("build"):
            a["builds"].add(int(o["build"]))
        a["phones"].add(o.get("diag"))
        if LEVELS.get(o.get("level"), 0) > LEVELS[a["level"]]:
            a["level"] = o["level"]
        a.setdefault("sample", {k: o.get(k) for k in ("cat", "code", "app")} | {"error": (o.get("error") or {}).get("type"), "at": (o.get("error") or {}).get("at")})
        i0 = issues.get(fp)
        if i0 and i0["state"] == "FIXED" and i0.get("fixedInBuild") and int(o.get("build") or 0) >= i0["fixedInBuild"] and o["ts"] > i0.get("fixedAt", 0):
            a["recurred"] = True
        if first is None or o["ts"] < first:
            first = o["ts"]
    for fp, a in agg.items():
        i = issues.get(fp)
        if i is None:
            i = issues[fp] = {"state": "NEW", "attempts": 0, "history": [], "fixedInBuild": None}
        i.update({"count": a["count"], "firstSeen": a["first"], "lastSeen": a["last"], "level": a["level"], "builds": sorted(a["builds"]),
                  "phones": len(a["phones"]), "sample": a["sample"]})
        if i["state"] == "FIXED" and a.get("recurred"):
            i["state"] = "RECURRING"
            i["history"].append({"at": now_ms, "event": "seen again on a build that includes the fix"})
    ledger["firstSeen"] = first
    ledger["schedule"] = schedule(ledger, now_ms)
    save(ledger_path, ledger)
    write_queue(root, ledger)
    return ledger


def schedule(ledger, now_ms):
    first = ledger.get("firstSeen")
    if first is None:
        return {"every": "6h", "reason": "no usage recorded yet"}
    days = (now_ms - first) / DAY
    if days < 15:
        return {"every": "6h", "reason": f"first 15 days of use (day {int(days) + 1})"}
    recent = [fp for fp, i in ledger["issues"].items() if i["state"] in UNRESOLVED - {"NEEDS_OWNER"}
              and LEVELS.get(i.get("level"), 0) >= LEVELS["ERROR"] and now_ms - i.get("lastSeen", 0) < 3 * DAY]
    recurring = [fp for fp, i in ledger["issues"].items() if i["state"] == "RECURRING"]
    if recent or recurring:
        return {"every": "6h", "reason": f"{len(recent)} recent unresolved error(s), {len(recurring)} recurring"}
    return {"every": "24h", "reason": "stable"}


def queue(ledger):
    """Issues to investigate now, most serious and most frequent first."""
    q = [(fp, i) for fp, i in ledger["issues"].items() if i["state"] in OPEN]
    return sorted(q, key=lambda x: (-LEVELS.get(x[1].get("level"), 0), -x[1].get("count", 0), x[0]))


def write_queue(root, ledger):
    q = queue(ledger)
    out = [f"# Maintenance queue\n", f"Schedule: every {ledger['schedule']['every']} — {ledger['schedule']['reason']}\n"]
    if not q:
        out.append("\nNothing to investigate.\n")
    for fp, i in q:
        s = i.get("sample", {})
        out.append(f"\n## {fp} — {i['state']} — {i.get('level')} × {i.get('count')}\n"
                   f"- {s.get('cat')}/{s.get('code')} {s.get('error') or ''} at {s.get('at') or '-'}\n"
                   f"- builds {i.get('builds')}, phones {i.get('phones')}, attempts {i.get('attempts')}\n")
    with open(os.path.join(root, "ledger", "queue.md"), "w") as f:
        f.write("".join(out))


def record(root, fp, event, note="", pr=None, build=None, now_ms=None):
    """The agent's record of what it did. Events: investigating, fix-proposed, fixed, fix-failed, needs-owner, ignored, not-reproducible."""
    now_ms = now_ms or int(time.time() * 1000)
    path = os.path.join(root, "ledger", "issues.json")
    ledger = load(path, {"issues": {}, "firstSeen": None})
    i = ledger["issues"].get(fp)
    if i is None:
        raise KeyError(f"unknown issue {fp}")
    transitions = {"investigating": "INVESTIGATING", "fix-proposed": "FIX_PROPOSED", "fixed": "FIXED", "needs-owner": "NEEDS_OWNER",
                   "ignored": "IGNORED", "not-reproducible": "NEEDS_OWNER"}
    if event == "fix-failed":
        i["attempts"] = i.get("attempts", 0) + 1
        i["state"] = "NEEDS_OWNER" if i["attempts"] >= MAX_ATTEMPTS else "NEW"
    elif event in transitions:
        i["state"] = transitions[event]
        if event == "fixed":
            if build is None:
                raise ValueError("fixed needs the build that carries the fix")
            i["fixedInBuild"] = int(build)
            i["fixedAt"] = now_ms
    else:
        raise ValueError(f"unknown event {event}")
    i["history"].append({"at": now_ms, "event": event, "note": note[:500], "pr": pr, "build": build})
    ledger["schedule"] = schedule(ledger, now_ms)
    save(path, ledger)
    write_queue(root, ledger)
    return i


def main(argv):
    root = argv[1] if len(argv) > 1 else "."
    if argv[0] == "update":
        l = update(root)
        print("TRIAGE " + json.dumps({"open": len(queue(l)), "schedule": l["schedule"]}))
    elif argv[0] == "record":
        _, root, fp, event, *rest = argv
        note = rest[0] if rest else ""
        opts = dict(a.split("=", 1) for a in rest[1:])
        record(root, fp, event, note, pr=opts.get("pr"), build=opts.get("build"))
    else:
        print("usage: triage.py update <root> | record <root> <fp> <event> [note] [pr=URL] [build=N]")
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
