#!/usr/bin/env python3
"""
Schema history of history.db, versions 1 to the current one (CP1-04).

Versions 1-8 predate this repository (the released v1.0.37 app shipped schema 1); they exist only as migration steps. Every
step in HistoryMigrations is a list of SQL strings, so the history is rebuilt exactly: start from the released schema 1, apply each
step in order on SQLite, and record sqlite_master after each version in app/schemas/history-sql/<n>.sql.

  python3 scripts/schema_history.py           regenerate the files
  python3 scripts/schema_history.py --check   fail if any committed version differs (an old step was edited) or is missing
"""
import os, re, sqlite3, sys

SRC = "app/src/main/java/pk/nisar/solarmaster/data/db/HistoryDb.kt"
OUT = "app/schemas/history-sql"
V1 = ("CREATE TABLE IF NOT EXISTS `day_usage` (`date` TEXT NOT NULL, `pv` REAL NOT NULL, `pvBatt` REAL NOT NULL, `gridBatt` REAL NOT NULL, "
      "`battLoad` REAL NOT NULL, `gridLoad` REAL NOT NULL, `outLoad` REAL NOT NULL, `peakPv` REAL NOT NULL, `peakLoad` REAL NOT NULL, PRIMARY KEY(`date`))")

def kotlin_strings(expr):
    out, i = [], 0
    while True:
        i = expr.find('"', i)
        if i < 0: return out
        j, buf = i + 1, []
        while expr[j] != '"':
            if expr[j] == '\\':
                buf.append({'n': '\n', 't': '\t', '"': '"', '\\': '\\', '$': '$'}[expr[j + 1]]); j += 2
            else:
                if expr[j] == '$' and (expr[j + 1].isalpha() or expr[j + 1] == '{'): sys.exit("string template in a migration: cannot rebuild")
                buf.append(expr[j]); j += 1
        out.append(''.join(buf)); i = j + 1

def elements(expr):
    """listOf("a" + "b", "c") -> ["ab", "c"]; a bare "x" -> ["x"]. Splits at top-level commas outside string literals."""
    if expr.startswith('"'): return [''.join(kotlin_strings(expr))]
    inner, parts, cur, ins, depth, k = expr[len("listOf("):-1], [], [], False, 0, 0
    while k < len(inner):
        c = inner[k]
        if c == '\\' and ins: cur.append(inner[k:k + 2]); k += 2; continue
        if c == '"': ins = not ins
        elif not ins and c in '([': depth += 1
        elif not ins and c in ')]': depth -= 1
        elif not ins and c == ',' and depth == 0: parts.append(''.join(cur)); cur = []; k += 1; continue
        cur.append(c); k += 1
    if ''.join(cur).strip(): parts.append(''.join(cur))
    return [''.join(kotlin_strings(x)) for x in parts if x.strip()]

def steps():
    src = open(SRC, encoding='utf-8').read()
    body = src[src.index("object HistoryMigrations {"):]
    found = {}
    for m in re.finditer(r'val V(\d+)_V(\d+) = (listOf\(|")', body):
        a, b = int(m.group(1)), int(m.group(2))
        start = m.start(3)
        if m.group(3) == '"':
            end = start + 1
            while body[end] != '"' or body[end - 1] == '\\': end += 1
            expr = body[start:end + 1]
        else:
            depth, k, ins = 0, start, False
            while True:
                c = body[k]
                if c == '"' and body[k - 1] != '\\': ins = not ins
                elif not ins and c == '(': depth += 1
                elif not ins and c == ')':
                    depth -= 1
                    if depth == 0: break
                k += 1
            expr = body[start:k + 1]
        assert b == a + 1, (a, b)
        found[a] = elements(expr)
    return [found[a] for a in sorted(found)], max(found) + 1

def dump(db):
    rows = db.execute("SELECT type, name, sql FROM sqlite_master WHERE name NOT LIKE 'sqlite_%' ORDER BY type, name").fetchall()
    return "".join(f"-- {t} {n}\n{(s or '').strip()};\n" for t, n, s in rows)

def build():
    sql, last = steps()
    db = sqlite3.connect(":memory:")
    db.execute(V1)
    out = {1: dump(db)}
    for v, stmts in enumerate(sql, start=2):
        for s in stmts: db.execute(s)
        out[v] = dump(db)
    return out, last

def main():
    versions, last = build()
    header = lambda v: f"-- history.db schema version {v}, rebuilt from the migration steps by scripts/schema_history.py. Do not edit.\n"
    if "--check" in sys.argv:
        bad = []
        for v, text in versions.items():
            p = os.path.join(OUT, f"{v}.sql")
            if not os.path.exists(p) or open(p, encoding='utf-8').read() != header(v) + text: bad.append(v)
        if bad: sys.exit(f"Schema history differs or is missing for versions {bad}: an existing migration step was changed, or a new one was not recorded")
        print(f"SCHEMA_HISTORY versions=1..{last} ok")
        return
    os.makedirs(OUT, exist_ok=True)
    for v, text in versions.items(): open(os.path.join(OUT, f"{v}.sql"), 'w', encoding='utf-8').write(header(v) + text)
    print(f"wrote {len(versions)} versions to {OUT}")

if __name__ == "__main__":
    main()
