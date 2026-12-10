"""Audit item 6: turns what GitHub says about maintenance pull requests into ledger events, deterministically and idempotently, so
an interrupted session, a failed CI run, a closed or stale pull request and a delayed release are all handled the same way every
time (each event has a stable key and is recorded once).

Input (produced in the agent's session):
  prs.json      gh pr list --state all --search "head:claude/maint-" --limit 200 \
                  --json number,url,headRefName,headRefOid,state,mergeCommit,mergeStateStatus,statusCheckRollup
  releases.json [{"tag": "v1.0.312", "build": 312, "commit": "<sha>"}, ...]   (from gh release list + git rev-list -n1 <tag>)
"""
import json, os, re, subprocess, sys, time

from maint import triage

BRANCH = re.compile(r"^claude/maint-([0-9a-f]{12})(?:-\d+)?$")
FAILED = {"FAILURE", "CANCELLED", "TIMED_OUT", "ACTION_REQUIRED", "STARTUP_FAILURE"}


def _checks(pr):
    """PENDING, FAILED, OK or NONE for the pull request's head commit (check runs and commit statuses)."""
    states = []
    for c in pr.get("statusCheckRollup") or []:
        if "status" not in c and "state" in c:                      # commit status
            s = (c.get("state") or "").upper()
            states.append("PENDING" if s in ("PENDING", "EXPECTED") else "FAILED" if s in ("FAILURE", "ERROR") else "OK")
        elif (c.get("status") or "").upper() != "COMPLETED":         # check run still going
            states.append("PENDING")
        else:
            states.append("FAILED" if (c.get("conclusion") or "").upper() in FAILED else "OK")
    if "PENDING" in states:
        return "PENDING"
    return "FAILED" if "FAILED" in states else ("OK" if states else "NONE")


def reconcile(root, prs, releases, contains, now_ms=None):
    """contains(commit, tag_commit) -> True when the release commit includes [commit]. Returns (recorded events, actions)."""
    now_ms = now_ms or int(time.time() * 1000)
    ledger = triage.fold(root, now_ms)
    recorded, actions = [], []
    seen_fps = set()
    for pr in sorted(prs, key=lambda p: p["number"]):
        m = BRANCH.match(pr.get("headRefName", ""))
        if not m or m.group(1) not in ledger["issues"]:
            continue
        fp = m.group(1); seen_fps.add(fp); n = pr["number"]; url = pr.get("url") or f"#{n}"
        state = pr.get("state", "").upper()
        if state == "MERGED":
            merge = (pr.get("mergeCommit") or {}).get("oid")
            rel = next((r for r in sorted(releases, key=lambda r: r["build"]) if merge and contains(merge, r["commit"])), None)
            if rel:
                if triage.record(root, fp, "fixed", f"released in {rel['tag']}", pr=url, build=rel["build"], now_ms=now_ms, key=f"{fp}-fixed-{n}"):
                    recorded.append((fp, "fixed", rel["build"]))
            else:
                actions.append((fp, "merged, waiting for a release (the release workflow reconsiders it)", url))
        elif state == "CLOSED":
            if triage.record(root, fp, "fix-failed", "pull request closed without merging", pr=url, now_ms=now_ms, key=f"{fp}-closed-{n}"):
                recorded.append((fp, "fix-failed", n))
        elif state == "OPEN":
            c = _checks(pr)
            if c == "FAILED":
                if triage.record(root, fp, "fix-failed", "CI failed", pr=url, now_ms=now_ms, key=f"{fp}-ci-{pr.get('headRefOid')}"):
                    recorded.append((fp, "fix-failed", n))
                actions.append((fp, "CI failed: fix on the same branch or close it", url))
            elif (pr.get("mergeStateStatus") or "").upper() in ("BEHIND", "DIRTY"):
                actions.append((fp, "stale: rebase onto main (CI runs again)", url))
            elif c == "PENDING":
                actions.append((fp, "CI running", url))
    for fp, i in ledger["issues"].items():
        if i["state"] == "FIX_PROPOSED" and fp not in seen_fps:
            last = max((h["at"] for h in i["history"] if h.get("event") == "fix-proposed"), default=now_ms)
            if now_ms - last > 2 * triage.DAY:
                if triage.record(root, fp, "fix-failed", "pull request not found", now_ms=now_ms, key=f"{fp}-missing-{last}"):
                    recorded.append((fp, "fix-failed", None))
            else:
                actions.append((fp, "pull request not visible yet", None))
    triage.fold(root, now_ms)
    return recorded, actions


def git_contains(repo):
    def f(commit, tag_commit):
        return subprocess.run(["git", "-C", repo, "merge-base", "--is-ancestor", commit, tag_commit], capture_output=True).returncode == 0
    return f


def main(argv):
    root, prs_path, rel_path, repo = argv
    with open(prs_path) as f:
        prs = json.load(f)
    with open(rel_path) as f:
        rel = json.load(f)
    recorded, actions = reconcile(root, prs, rel, git_contains(repo))
    print("RECONCILE " + json.dumps({"recorded": recorded, "actions": actions}))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
