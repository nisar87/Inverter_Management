"""Audit item 2: may the code of release TAG run on installations that the current code (BASE) has already used?

Static part (this module): every Room database must have the same newest schema version and the same identity hash in both trees.
An older app cannot open a database a newer app has upgraded (and destructive fallback is forbidden), so any difference refuses the
rollback. The dynamic part runs on the emulator (scripts/upgrade-check.sh): BASE's app is used with real-shaped data, then the
rollback build is installed over it and must start without a crash and without losing rows or settings.

  python3 -m maint.rollback_check <base ref> <tag>
"""
import json, re, subprocess, sys

from maint.gate import ROOT

SCHEMAS = "app/schemas"


def git(*a):
    return subprocess.run(["git", "-C", ROOT, *a], capture_output=True, text=True, check=True).stdout


def schema_heads(ref):
    out = {}
    for line in git("ls-tree", "-r", "--name-only", ref, "--", SCHEMAS).splitlines():
        m = re.match(rf"^{SCHEMAS}/([^/]+)/(\d+)\.json$", line)
        if m:
            db, v = m.group(1), int(m.group(2))
            if v > out.get(db, (0, None))[0]:
                out[db] = (v, line)
    return {db: (v, json.loads(git("show", f"{ref}:{path}"))["database"]["identityHash"]) for db, (v, path) in out.items()}


def compatible(base, tag, heads=schema_heads):
    b, t = heads(base), heads(tag)
    problems = []
    for db, (v, h) in b.items():
        if db not in t:
            problems.append(f"{db}: the release has no such database")
        elif t[db][0] != v:
            problems.append(f"{db}: schema {v} in use, the release knows {t[db][0]}")
        elif t[db][1] != h:
            problems.append(f"{db}: same version {v} but a different schema")
    return not problems, problems


def main(argv):
    ok, problems = compatible(argv[0], argv[1])
    print("ROLLBACK_SCHEMA " + json.dumps({"compatible": ok, "problems": problems}))
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
