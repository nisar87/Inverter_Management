#!/usr/bin/env python3
"""Audit item 2: data for the upgrade / rollback check on the emulator — an installation that has been used, not an empty one.

  upgrade_fixture.py build <schemas dir> <out dir>    databases at the newest schema version of that tree, rows in every table
  upgrade_fixture.py snapshot <dir with pulled files>  JSON: schema version, identity, rows per table, preference keys
  upgrade_fixture.py compare <before.json> <after.json>  exit 1 when data, schema or settings were lost or reset

The databases are created exactly as Room creates them (entity and index SQL, room_master_table identity, user_version), so the
app opens them as its own. Commissioning state, approvals and other settings live in the preferences file; the check requires that
every setting that existed before the change still exists after it, unchanged where the check put a marker.
"""
import datetime, glob, json, os, re, sqlite3, sys, time
from xml.etree import ElementTree

DB_FILES = {"pk.nisar.solarmaster.data.db.HistoryDatabase": "history.db", "pk.nisar.solarmaster.data.db.SharedMinuteDatabase": "shared_minutes.db"}
ROWS = 3


def value(affinity, i, col):
    a = (affinity or "TEXT").upper()
    if a == "INTEGER":
        # recent times (minutes ago), so no retention rule removes the rows between the two snapshots
        return int(time.time() * 1000) - (i + 1) * 60_000 if re.search(r"(?i)(time|ms|at|since|until|ts)$", col) else i + 1
    if a == "REAL":
        return 1.5 + i
    if a == "BLOB":
        return bytes([i + 1])
    c = col.lower()
    if c.endswith("date") or c in ("day", "period"):
        return (datetime.date.today() - datetime.timedelta(days=i)).isoformat()
    if any(k in c for k in ("json", "params", "parameters", "provenance", "applicability", "payload", "evidence", "features", "response", "request", "body")):
        return "{}"
    return f"upgrade-check-{col}-{i}"


def build(schemas, out):
    os.makedirs(out, exist_ok=True)
    made = {}
    for d, name in DB_FILES.items():
        versions = sorted(int(os.path.basename(p)[:-5]) for p in glob.glob(os.path.join(schemas, d, "*.json")))
        if not versions:
            continue
        with open(os.path.join(schemas, d, f"{versions[-1]}.json")) as f:
            db = json.load(f)["database"]
        path = os.path.join(out, name)
        if os.path.exists(path):
            os.remove(path)
        con = sqlite3.connect(path)
        con.execute("PRAGMA foreign_keys=OFF")
        for e in db["entities"]:
            con.execute(e["createSql"].replace("${TABLE_NAME}", e["tableName"]))
            for ix in e.get("indices", []):
                con.execute(ix["createSql"].replace("${TABLE_NAME}", e["tableName"]))
        for v in db.get("views", []):
            con.execute(v["createSql"].replace("${VIEW_NAME}", v["viewName"]))
        for q in db.get("setupQueries", []):
            con.execute(q)
        seeded = 0
        for e in db["entities"]:
            cols = [c for c in e["fields"]]
            ok = 0
            for i in range(ROWS):
                vals = [value(c.get("affinity"), i, c["columnName"]) for c in cols]
                try:
                    con.execute(f"INSERT INTO `{e['tableName']}` ({','.join('`'+c['columnName']+'`' for c in cols)}) VALUES ({','.join('?'*len(cols))})", vals)
                    ok += 1
                except sqlite3.DatabaseError:
                    pass
            seeded += ok > 0
        con.execute(f"PRAGMA user_version={db['version']}")
        con.commit(); con.close()
        made[name] = {"version": db["version"], "tables": len(db["entities"]), "seeded": seeded}
    print("UPGRADE_FIXTURE " + json.dumps(made, sort_keys=True))


def snapshot(d):
    snap = {"databases": {}, "prefs": {}}
    for name in DB_FILES.values():
        p = os.path.join(d, name)
        if not os.path.exists(p):
            continue
        con = sqlite3.connect(p)
        tables = [r[0] for r in con.execute("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' AND name NOT IN ('android_metadata','room_master_table')")]
        snap["databases"][name] = {"version": con.execute("PRAGMA user_version").fetchone()[0],
                                   "identity": (con.execute("SELECT identity_hash FROM room_master_table WHERE id=42").fetchone() or [None])[0],
                                   "rows": {t: con.execute(f"SELECT COUNT(*) FROM `{t}`").fetchone()[0] for t in tables},
                                   "integrity": con.execute("PRAGMA integrity_check").fetchone()[0]}
        con.close()
    p = os.path.join(d, "solar.xml")
    if os.path.exists(p):
        for el in ElementTree.parse(p).getroot():
            snap["prefs"][el.get("name")] = el.get("value") if el.get("value") is not None else (el.text or "")
    print(json.dumps(snap, sort_keys=True))


def compare(before_path, after_path):
    with open(before_path) as f:
        b = json.load(f)
    with open(after_path) as f:
        a = json.load(f)
    problems = []
    for name, db in b["databases"].items():
        n = a["databases"].get(name)
        if n is None:
            problems.append(f"{name} disappeared"); continue
        if n["integrity"] != "ok":
            problems.append(f"{name} integrity {n['integrity']}")
        if n["version"] < db["version"]:
            problems.append(f"{name} schema went back from {db['version']} to {n['version']}")
        for t, rows in db["rows"].items():
            if t in n["rows"] and n["rows"][t] < rows:
                problems.append(f"{name}.{t} lost rows ({rows} -> {n['rows'][t]})")
            if t not in n["rows"]:
                problems.append(f"{name}.{t} disappeared")
    for k, v in b["prefs"].items():
        if k not in a["prefs"]:
            problems.append(f"setting {k} was removed")
        elif k.startswith("upgrade_check_") and a["prefs"][k] != v:
            problems.append(f"setting {k} was changed")
    print("UPGRADE_COMPARE " + json.dumps({"problems": problems, "databases": sorted(b["databases"]), "settings": len(b["prefs"])}))
    return 1 if problems or not b["databases"] else 0


if __name__ == "__main__":
    cmd = sys.argv[1]
    if cmd == "build":
        build(sys.argv[2], sys.argv[3])
    elif cmd == "snapshot":
        snapshot(sys.argv[2])
    elif cmd == "compare":
        sys.exit(compare(sys.argv[2], sys.argv[3]))
