"""M04: decides whether a maintenance change may be published without the owner looking at it.

A change is ROUTINE (eligible for unattended release, once the owner has enabled it) only when ALL hold:
  * no file in a protected area changed (electrical safety and protection limits, physical switching, command and authority
    enforcement, credentials/encryption/updates/diagnostic redaction, CI and release machinery, dependencies and build settings);
  * no added line mentions actuation, interlocks, protection limits, authority or commissioning, wherever it is;
  * the credential scan of the added lines is clean;
  * it carries a regression test (a changed or added test file);
  * it is small (at most MAX_FILES files and MAX_LINES changed lines).
A ROLLBACK — the change's tree is exactly the tree of an earlier published release — is always routine: it restores code that was
already released. Everything else is labelled needs-owner-review and is never merged or published automatically.
"""
import fnmatch, json, os, re, subprocess, sys

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, "..", "..", ".."))
MAX_FILES = 15
MAX_LINES = 400

PROTECTED = [
    # physical switching, command execution and safety interlocks
    "app/src/main/java/pk/nisar/solarmaster/core/CommandInterlocks.kt", "app/src/main/java/pk/nisar/solarmaster/core/CommandRunner.kt",
    "app/src/main/java/pk/nisar/solarmaster/core/Commands.kt", "app/src/main/java/pk/nisar/solarmaster/core/GridRequests.kt",
    "app/src/main/java/pk/nisar/solarmaster/core/Automation.kt", "app/src/main/java/pk/nisar/solarmaster/core/AutoLogic.kt",
    "app/src/main/java/pk/nisar/solarmaster/core/Tuner.kt", "app/src/main/java/pk/nisar/solarmaster/core/TunerRun.kt",
    "app/src/main/java/pk/nisar/solarmaster/core/EnergyDecisionEngine.kt", "app/src/main/java/pk/nisar/solarmaster/core/Readiness.kt",
    "app/src/main/java/pk/nisar/solarmaster/core/WorkPermission.kt", "app/src/main/java/pk/nisar/solarmaster/core/TuyaProtocol.kt",
    "app/src/main/java/pk/nisar/solarmaster/service/SimController.kt", "app/src/main/java/pk/nisar/solarmaster/service/TuyaMonitor.kt",
    "app/src/main/java/pk/nisar/solarmaster/ui/AutomationScreen.kt",
    # authority and enrollment
    "app/src/main/java/pk/nisar/solarmaster/core/DeviceLink.kt", "app/src/main/java/pk/nisar/solarmaster/data/DeviceLinkRepository.kt",
    "app/src/main/java/pk/nisar/solarmaster/data/AsyncAuthority.kt", "app/src/main/java/pk/nisar/solarmaster/core/LocalTls.kt",
    "app/src/main/java/pk/nisar/solarmaster/core/PinGuard.kt", "app/src/main/java/pk/nisar/solarmaster/core/Biometric.kt",
    "server/authority.js", "server/auth.js", "server/pairing.js", "server/tls.js", "server/server.js", "server/ai-*.js",
    # credentials, encryption, updates, diagnostics privacy
    "app/src/main/java/pk/nisar/solarmaster/data/Store.kt", "app/src/main/java/pk/nisar/solarmaster/data/SecretMigration.kt",
    "app/src/main/java/pk/nisar/solarmaster/data/Updater.kt", "app/src/main/java/pk/nisar/solarmaster/data/UpdateLogic.kt",
    "app/src/main/java/pk/nisar/solarmaster/data/GoogleDrive.kt", "app/src/main/java/pk/nisar/solarmaster/data/VaultRepository.kt",
    "app/src/main/java/pk/nisar/solarmaster/data/DiagnosticsRepository.kt",
    "app/src/main/java/pk/nisar/solarmaster/core/ArchiveKeys.kt", "app/src/main/java/pk/nisar/solarmaster/core/CredentialVault.kt",
    "app/src/main/java/pk/nisar/solarmaster/core/Diagnostics.kt", "app/src/main/java/pk/nisar/solarmaster/core/DiagBatch.kt",
    "server/vault.js", "server/env-file.js",
    # build, dependencies, CI, release and this gate
    "app/build.gradle.kts", "build.gradle.kts", "settings.gradle.kts", "gradle.properties", "gradle/*", "server/package.json", "server/package-lock.json",
    "app/src/main/AndroidManifest.xml", "app/src/main/res/xml/*", "app/proguard-rules.pro", ".github/*", "scripts/*", "tools/maintenance/*",
    "app/schemas/*",
]
SENSITIVE_WORDS = re.compile(r"(?i)actuat|interlock|protection|cut[- ]?off|max(?:imum)?[_ ]?(?:current|voltage|amps?)|over[_ ]?(?:voltage|current)|"
                             r"authorit|commission|controllerId|NoActuator|dispatch|breaker\.(?:on|off)|setGrid|switchGrid")
TEST_PATHS = ["app/src/test/*", "app/src/androidTest/*", "server/test/*", "tools/maintenance/tests/*"]


def git(*args):
    return subprocess.run(["git", "-C", ROOT, *args], capture_output=True, text=True, check=True).stdout


def match(path, patterns):
    return any(fnmatch.fnmatch(path, p) or path == p for p in patterns)


def release_trees():
    out = {}
    for tag in git("tag", "--list", "v1.0.*").split():
        try:
            out[git("rev-parse", f"{tag}^{{tree}}").strip()] = tag
        except subprocess.CalledProcessError:
            pass
    return out


def evaluate(base, head, files=None, added=None, trees=None):
    """Pure decision from the changed files and added lines (tests call this directly)."""
    if files is None:
        files = [l.split("\t") for l in git("diff", "--numstat", base, head).splitlines() if l.strip()]
        files = [(p, (int(a) if a != "-" else 0) + (int(d) if d != "-" else 0)) for a, d, p in files]
    if added is None:
        added = [l[1:] for l in git("diff", "--unified=0", "--no-color", base, head).splitlines() if l.startswith("+") and not l.startswith("+++")]
    trees = release_trees() if trees is None else trees
    try:
        head_tree = git("rev-parse", f"{head}^{{tree}}").strip()
    except Exception:
        head_tree = None
    rollback = trees.get(head_tree)
    reasons = []
    protected = [p for p, _ in files if match(p, PROTECTED)]
    if protected:
        reasons.append("protected area: " + ", ".join(sorted(protected)[:10]))
    words = sorted({m.group(0).lower() for l in added for m in [SENSITIVE_WORDS.search(l)] if m})
    if words:
        reasons.append("safety/authority wording in added lines: " + ", ".join(words[:8]))
    if not any(match(p, TEST_PATHS) for p, _ in files):
        reasons.append("no regression test changed or added")
    if len(files) > MAX_FILES or sum(n for _, n in files) > MAX_LINES:
        reasons.append(f"too large for unattended release ({len(files)} files, {sum(n for _, n in files)} lines)")
    scan = subprocess.run([sys.executable, os.path.join(ROOT, "scripts", "secret_scan.py"), "diff", base, head], capture_output=True, text=True) \
        if base and head else None
    secret_ok = scan is None or scan.returncode == 0
    if not secret_ok:
        reasons.append("credential scan found something in the added lines")
    if rollback and secret_ok:
        return {"routine": True, "rollback": rollback, "reasons": [], "protected": protected}
    return {"routine": not reasons, "rollback": None, "reasons": reasons, "protected": protected, "secretScanClean": secret_ok}


def main(argv):
    base, head = argv[0], argv[1]
    v = evaluate(base, head)
    print("MAINTENANCE_GATE " + json.dumps(v, sort_keys=True))
    out = os.environ.get("GITHUB_OUTPUT")
    if out:
        with open(out, "a") as f:
            f.write(f"routine={'true' if v['routine'] else 'false'}\nrollback={v['rollback'] or ''}\nsecret_clean={'true' if v.get('secretScanClean', True) else 'false'}\n")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
