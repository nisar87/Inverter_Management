"""Audit item 4: is a new app release needed? Yes when anything that goes INTO the APK changed since the latest published release —
the app source and build files AND the build settings that are not files, such as DIAG_PUBLIC_KEY (built into the app). The
fingerprint of those inputs is written into every release's notes ("build-inputs: <sha256>") and compared with the latest one.
A release without the line (every release before this mechanism, e.g. v1.0.37) always counts as different.

  python3 -m maint.release_inputs <repo> [previous release notes file]   prints build-inputs and release=true|false
"""
import hashlib, os, re, subprocess, sys

PATHS = ["app", "build.gradle.kts", "settings.gradle.kts", "gradle.properties", "gradle"]
SETTINGS = ["DIAG_PUBLIC_KEY"]


def fingerprint(repo, env=os.environ, rev="HEAD"):
    h = hashlib.sha256()
    for p in PATHS:
        r = subprocess.run(["git", "-C", repo, "rev-parse", f"{rev}:{p}"], capture_output=True, text=True)
        h.update(f"{p}={r.stdout.strip() if r.returncode == 0 else '-'}\n".encode())
    for k in SETTINGS:
        h.update(f"{k}={hashlib.sha256(env.get(k, '').strip().encode()).hexdigest()}\n".encode())
    return h.hexdigest()


def previous(notes):
    m = re.search(r"(?m)^build-inputs: ([0-9a-f]{64})\s*$", notes or "")
    return m.group(1) if m else None


def needed(notes, fp):
    return previous(notes) != fp


def main(argv):
    fp = fingerprint(argv[0])
    notes = open(argv[1]).read() if len(argv) > 1 and os.path.exists(argv[1]) else ""
    need = needed(notes, fp)
    print(f"build_inputs={fp}\nrelease={'true' if need else 'false'}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
