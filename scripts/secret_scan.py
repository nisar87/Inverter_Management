#!/usr/bin/env python3
"""M07: credential leak scanner. Prints only WHERE something credential-shaped is (file, line, kind, short fingerprint) —
never the value. Exit 1 when an unallowlisted finding exists.

Usage:
  secret_scan.py tree [PATH...]        working tree (default: git ls-files)
  secret_scan.py history               every blob reachable from any ref, every commit message
  secret_scan.py files PATH...         arbitrary files or directories (unpacked APK, CI logs, diagnostic batches, backups)
  secret_scan.py diff BASE HEAD        only lines added between two commits (maintenance gate)

Allowlist: scripts/secret_scan_allow.txt holds fingerprints (first 10 hex of SHA-256 of the matched value) of known test
fixtures, one per line with a comment. A fingerprint reveals nothing useful about a high-entropy value.
"""
import hashlib, math, os, re, subprocess, sys, zipfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ALLOW_FILE = os.path.join(ROOT, "scripts", "secret_scan_allow.txt")

RULES = [
    ("private-key", re.compile(r"-----BEGIN (?:RSA |EC |OPENSSH |DSA |ENCRYPTED )?PRIVATE KEY-----")),
    ("github-token", re.compile(r"\b(?:ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9]{36,}\b|\bgithub_pat_[A-Za-z0-9_]{60,}\b")),
    ("openai-key", re.compile(r"\bsk-(?:proj-|svcacct-|admin-)?[A-Za-z0-9_-]{20,}\b")),
    ("google-api-key", re.compile(r"\bAIza[0-9A-Za-z_-]{35}\b")),
    ("google-oauth-secret", re.compile(r"\bGOCSPX-[0-9A-Za-z_-]{20,}\b")),
    ("google-oauth-token", re.compile(r"\bya29\.[0-9A-Za-z_-]{20,}\b")),
    ("service-account", re.compile(r"\"type\"\s*:\s*\"service_account\"")),
    ("aws-key", re.compile(r"\b(?:AKIA|ASIA)[0-9A-Z]{16}\b")),
    ("slack-token", re.compile(r"\bxox[abprs]-[0-9A-Za-z-]{10,}\b")),
    ("jwt", re.compile(r"\beyJ[A-Za-z0-9_-]{10,}\.eyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\b")),
    ("bearer", re.compile(r"(?i)\bauthorization\s*[:=]\s*[\"']?bearer\s+([A-Za-z0-9._~+/=-]{20,})")),
    # name = "value" assignments of credential-like names with a high-entropy literal value
    ("assignment", re.compile(r"(?i)\b(?:api[_-]?key|apikey|secret|password|passwd|token|local[_-]?key|tuya[_-]?key|access[_-]?key|client[_-]?secret|private[_-]?key)\w*\s*[:=]\s*[\"']([^\"'\s$]{12,})[\"']")),
    # signing passwords are often short words: any literal value counts (Gradle/Groovy signing configs)
    ("signing-password", re.compile(r"(?i)\b(?:storePassword|keyPassword|store_password|key_password)\s*[:=(]\s*[\"']([^\"'$]{3,})[\"']")),
    ("env-assignment", re.compile(r"(?m)^\s*(?:export\s+)?(?:SOLAR_API_KEY|OPENAI_API_KEY|ANTHROPIC_API_KEY|TUYA_LOCAL_KEY|TUYA_DEVICE_ID|KEYSTORE_PASSWORD|KEY_PASSWORD|DIAG_PRIVATE_KEY|GDRIVE_SA_JSON|PASSCODE_HASH)\s*=\s*([^\s#$\"'<>.]{8,})")),
]
BINARY_SUSPECTS = (".jks", ".keystore", ".p12", ".pfx", ".pem", ".key", ".env")
PLACEHOLDER = re.compile(r"(?i)^(x+|\*+|\.+|test|dummy|fake|example|placeholder|changeme|redacted|your[_-].*|<.*>|\$\{?.*\}?|null|none|0+)$|\.\.\.")


def entropy(s):
    if not s:
        return 0.0
    n = len(s)
    return -sum(c / n * math.log2(c / n) for c in (s.count(x) for x in set(s)))


def fp(v):
    return hashlib.sha256(v.encode("utf-8", "replace")).hexdigest()[:10]


def allowlist():
    out = set()
    if os.path.exists(ALLOW_FILE):
        for line in open(ALLOW_FILE, encoding="utf-8"):
            t = line.split("#", 1)[0].strip()
            if t:
                out.add(t)
    return out


def scan_text(text, where, findings):
    for lineno, line in enumerate(text.splitlines(), 1):
        if len(line) > 20000:
            line = line[:20000]
        for kind, rx in RULES:
            for m in rx.finditer(line):
                value = m.group(1) if m.groups() and m.group(1) else m.group(0)
                if kind == "signing-password" and PLACEHOLDER.search(value):
                    continue
                if kind in ("assignment", "env-assignment", "bearer"):
                    if PLACEHOLDER.search(value) or entropy(value) < 3.3:
                        continue
                findings.append((where, lineno, kind, fp(value)))


def read_blob(path):
    try:
        with open(path, "rb") as f:
            data = f.read(8 * 1024 * 1024)
    except OSError:
        return None
    if b"\0" in data[:4096]:
        return None
    return data.decode("utf-8", "replace")


def scan_path(path, findings, label=None):
    label = label or os.path.relpath(path, ROOT) if path.startswith(ROOT) else (label or path)
    low = path.lower()
    if low.endswith(BINARY_SUSPECTS) and not low.endswith(".pem.example"):
        findings.append((label, 0, "credential-file", fp(label)))
    if low.endswith((".apk", ".zip", ".jar", ".aab")):
        try:
            with zipfile.ZipFile(path) as z:
                for info in z.infolist():
                    if info.file_size > 32 * 1024 * 1024:
                        continue
                    data = z.read(info)
                    name = f"{label}!{info.filename}"
                    if info.filename.lower().endswith(BINARY_SUSPECTS):
                        findings.append((name, 0, "credential-file", fp(name)))
                    # dex and resources are binary: scan printable runs
                    text = data.decode("latin-1")
                    runs = "\n".join(re.findall(r"[\x20-\x7e]{12,}", text))
                    scan_text(runs, name, findings)
        except zipfile.BadZipFile:
            pass
        return
    t = read_blob(path)
    if t is not None:
        scan_text(t, label, findings)


def git(*args):
    return subprocess.run(["git", "-C", ROOT, *args], capture_output=True, check=True).stdout


def mode_tree(paths):
    findings = []
    files = paths or [os.path.join(ROOT, p) for p in git("ls-files", "-z").decode().split("\0") if p]
    for p in files:
        if os.path.isdir(p):
            for d, _, fs in os.walk(p):
                for f in fs:
                    scan_path(os.path.join(d, f), findings)
        elif os.path.exists(p):
            scan_path(p, findings)
    return findings


def mode_history():
    findings = []
    seen = set()
    revs = git("rev-list", "--all", "--objects").decode().splitlines()
    for line in revs:
        parts = line.split(" ", 1)
        sha = parts[0]
        name = parts[1] if len(parts) > 1 else None
        if name is None or sha in seen:
            continue
        seen.add(sha)
        kind = git("cat-file", "-t", sha).decode().strip()
        if kind != "blob":
            continue
        if name.lower().endswith(BINARY_SUSPECTS):
            findings.append((f"{name}@{sha[:8]}", 0, "credential-file", fp(sha)))
        data = git("cat-file", "-p", sha)
        if len(data) > 8 * 1024 * 1024 or b"\0" in data[:4096]:
            continue
        scan_text(data.decode("utf-8", "replace"), f"{name}@{sha[:8]}", findings)
    log = git("log", "--all", "--format=%H%n%B%n--END--").decode("utf-8", "replace")
    scan_text(log, "commit-messages", findings)
    return findings


def mode_diff(base, head):
    findings = []
    diff = git("diff", "--unified=0", "--no-color", base, head).decode("utf-8", "replace")
    current = "?"
    for line in diff.splitlines():
        if line.startswith("+++ b/"):
            current = line[6:]
            if current.lower().endswith(BINARY_SUSPECTS):
                findings.append((current, 0, "credential-file", fp(current)))
        elif line.startswith("+") and not line.startswith("+++"):
            scan_text(line[1:], current, findings)
    return findings


def main(argv):
    if not argv:
        print(__doc__)
        return 2
    mode, rest = argv[0], argv[1:]
    if mode == "tree":
        findings = mode_tree([os.path.abspath(p) for p in rest])
    elif mode == "history":
        findings = mode_history()
    elif mode == "files":
        findings = mode_tree([os.path.abspath(p) for p in rest])
    elif mode == "diff":
        findings = mode_diff(rest[0], rest[1])
    else:
        print(__doc__)
        return 2
    allowed = allowlist()
    bad = [f for f in findings if f[3] not in allowed]
    for where, line, kind, f in sorted(set(bad)):
        print(f"SECRET_SCAN {kind} {where}:{line} fp={f}")
    print(f"SECRET_SCAN_SUMMARY mode={mode} findings={len(set(bad))} allowlisted={len(set(findings)) - len(set(bad))}")
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
