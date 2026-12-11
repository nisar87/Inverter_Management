"""M04 / audit item 1: decides whether a maintenance change may be published without the owner looking at it. FAIL-CLOSED: a change
is routine only when EVERY changed file is on a short allowlist of low-risk paths; anything else — every file in core/, data/,
service/ and server/ (battery, charging, decisions, switching, authority, credentials, security), any new kind of file, CI, build
and dependency settings, the maintenance tooling itself, deletions, renames and binary files — needs the owner's review.

ROUTINE requires all of:
  * every changed path is allowlisted (tests, documentation, strings and images, and presentation-only screens);
  * no added line mentions actuation, interlocks, protection limits, battery or charge limits, authority or commissioning;
  * the credential scan of the added lines is clean;
  * a regression test is added or changed;
  * at most MAX_FILES files and MAX_LINES changed lines.
ROLLBACK (always routine once verified): the product code (app/, server/, build files) is exactly that of a published release,
nothing else differs from the base branch, and the release's database schemas match the ones in use (maint.rollback_check).
"""
import fnmatch, json, os, re, subprocess, sys

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, "..", "..", ".."))
MAX_FILES = 12
MAX_LINES = 300
PRODUCT = ["app", "server", "build.gradle.kts", "settings.gradle.kts", "gradle.properties", "gradle"]
UI = "app/src/main/java/pk/nisar/solarmaster/ui/"
ALLOW = ["app/src/test/*", "app/src/androidTest/*", "server/test/*", "tools/maintenance/tests/*", "docs/*",
         "app/src/main/res/values/strings.xml", "app/src/main/res/values-*/strings.xml", "app/src/main/res/drawable*/*.png",
         "app/src/main/res/drawable*/*.xml", UI + "*.kt", UI + "quality/*.kt"]
# Presentation files that nevertheless show or change settings, automation, credentials, enrollment, backups or switching.
UI_DENY = re.compile(r"(Automation|Settings|Link|Archive|Diagnostics|Gate|Commission|Battery|Charge|Grid|Tuner|Control|Switch|Breaker|"
                     r"Recovery|Backup|Update|Security|Pin|Auth|Owner|Enrol|Pair|Safety|Maintenance|Equipment|Readiness)", re.I)
SENSITIVE_WORDS = re.compile(r"(?i)actuat|interlock|protection|cut[- ]?off|max(?:imum)?[_ ]?(?:current|voltage|amps?|charge|discharge)|"
                             r"over[_ ]?(?:voltage|current)|float|bulk|absorption|equali[sz]|soc[_ ]?(?:limit|min|max)|reserve|"
                             r"authorit|commission|controllerId|NoActuator|dispatch|breaker\.(?:on|off)|setGrid|switchGrid|apiKey|tuyaKey|token|secret|"
                             r"password|encrypt|decrypt|signature|certificate")
TEST_PATHS = ["app/src/test/*", "app/src/androidTest/*", "server/test/*", "tools/maintenance/tests/*"]


def git(*args):
    return subprocess.run(["git", "-C", ROOT, *args], capture_output=True, text=True, check=True).stdout


def match(path, patterns):
    return any(fnmatch.fnmatch(path, p) for p in patterns)


def allowlisted(path):
    if not match(path, ALLOW):
        return False
    if path.startswith(UI) and UI_DENY.search(os.path.basename(path)):
        return False
    return True


def changes(base, head):
    """[(status, path, changed lines, binary)] including deletions and renames."""
    status = {}
    for l in git("diff", "--name-status", "-M", base, head).splitlines():
        parts = l.split("\t")
        status[parts[-1]] = parts[0][0]
        if parts[0].startswith("R"):
            status[parts[1]] = "R"
    out = []
    for l in git("diff", "--numstat", "-M", base, head).splitlines():
        a, d, p = l.split("\t")
        p = p.split(" => ")[-1].replace("}", "").replace("{", "") if "=>" in p else p
        out.append((status.get(p, "M"), p, (0 if a == "-" else int(a)) + (0 if d == "-" else int(d)), a == "-"))
    return out


def release_tags():
    return [t for t in git("tag", "--list", "v1.0.*").split() if re.match(r"^v1\.0\.\d+$", t)]


def rollback_of(base, head):
    """The release tag whose product code the head restores exactly, when nothing else differs from base; else None."""
    others = [p for p in git("diff", "--name-only", base, head).splitlines() if not any(p == x or p.startswith(x + "/") for x in PRODUCT)]
    if others:
        return None
    for tag in sorted(release_tags(), key=lambda t: -int(t.rsplit(".", 1)[1])):
        if subprocess.run(["git", "-C", ROOT, "diff", "--quiet", tag, head, "--", *PRODUCT]).returncode == 0:
            return tag
    return None


def evaluate(base, head, files=None, added=None, rollback=None, schema_ok=None):
    """Pure decision from the changed files and added lines when given (tests); otherwise read from Git."""
    if files is None:
        files = changes(base, head)
    if added is None:
        added = [l[1:] for l in git("diff", "--unified=0", "--no-color", base, head).splitlines() if l.startswith("+") and not l.startswith("+++")]
    scan_ok = True
    if base and head:
        scan_ok = subprocess.run([sys.executable, os.path.join(ROOT, "scripts", "secret_scan.py"), "diff", base, head], capture_output=True).returncode == 0
    if rollback is None and base and head:
        rollback = rollback_of(base, head)
    if rollback:
        if schema_ok is None:
            from maint.rollback_check import compatible
            schema_ok, problems = compatible(base, rollback)
        else:
            problems = [] if schema_ok else ["schema differs"]
        ok = scan_ok and schema_ok
        return {"routine": ok, "rollback": rollback, "reasons": ([] if scan_ok else ["credential scan"]) + problems, "secretScanClean": scan_ok}
    reasons = []
    outside = sorted(p for _, p, _, _ in files if not allowlisted(p))
    if outside:
        reasons.append("needs owner review: " + ", ".join(outside[:10]) + (" …" if len(outside) > 10 else ""))
    odd = sorted(p for s, p, _, b in files if s in ("D", "R") or b)
    if odd:
        reasons.append("deleted, renamed or binary files: " + ", ".join(odd[:5]))
    words = sorted({m.group(0).lower() for l in added for m in [SENSITIVE_WORDS.search(l)] if m})
    if words:
        reasons.append("safety, battery, authority or security wording in added lines: " + ", ".join(words[:8]))
    if not any(match(p, TEST_PATHS) for s, p, _, _ in files if s != "D"):
        reasons.append("no regression test changed or added")
    if len(files) > MAX_FILES or sum(n for _, _, n, _ in files) > MAX_LINES:
        reasons.append(f"too large for unattended release ({len(files)} files, {sum(n for _, _, n, _ in files)} lines)")
    if not scan_ok:
        reasons.append("credential scan found something in the added lines")
    return {"routine": not reasons, "rollback": None, "reasons": reasons, "secretScanClean": scan_ok}


def main(argv):
    v = evaluate(argv[0], argv[1])
    print("MAINTENANCE_GATE " + json.dumps(v, sort_keys=True))
    out = os.environ.get("GITHUB_OUTPUT")
    if out:
        with open(out, "a") as f:
            f.write(f"routine={'true' if v['routine'] else 'false'}\nrollback={v['rollback'] or ''}\nsecret_clean={'true' if v['secretScanClean'] else 'false'}\n")
    return 0


if __name__ == "__main__":
    sys.path.insert(0, os.path.dirname(HERE))
    sys.exit(main(sys.argv[1:]))
