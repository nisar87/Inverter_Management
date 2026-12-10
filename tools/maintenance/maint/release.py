"""M04 / audit item 1: publishes authorized routine maintenance fixes — and reconsiders the ones the daily limit delayed.

Run by .github/workflows/maintenance-release.yml after every "Build APK" run and every hour. For each open same-repository pull
request from claude/maint-* or claude/rollback-* to main, oldest first, at most one per run:
  1. the owner's policy MAINTENANCE_AUTOPUBLISH must be "true" (it is not, until the owner approves);
  2. every mandatory CI job (build, android-device) must have SUCCEEDED for exactly the pull request's head commit;
  3. the head must already contain main, so the merged tree is exactly the tested tree (checked again after the merge);
  4. the gate, run from main's code, must call it routine (a rollback also needs compatible database schemas);
  5. at most one maintenance release a day — a delayed fix stays open and is merged by a later run (a rollback is never delayed).
Then the pull request is squash-merged with --match-head-commit, the tree of main is compared with the tested tree, and the release
build is started on main. That build runs the complete suite again, and only then is the APK signed and published.
"""
import json, os, re, subprocess, sys, time

from maint import gate

MANDATORY = ("build", "android-device")      # the gate itself is re-run here, from main's code
BRANCH = re.compile(r"^claude/(maint|rollback)-[A-Za-z0-9._-]+$")
DAY_S = 86_400


def run(*a, check=True):
    return subprocess.run(list(a), capture_output=True, text=True, check=check).stdout


def gh_json(*a):
    return json.loads(run("gh", *a) or "null")


def checks_passed(check_runs, head):
    """Every mandatory job has a completed, successful run for this commit (the newest run of each name counts)."""
    newest = {}
    for c in check_runs:
        if c.get("head_sha") != head or c.get("name") not in MANDATORY:
            continue
        if c["name"] not in newest or c.get("started_at", "") > newest[c["name"]].get("started_at", ""):
            newest[c["name"]] = c
    missing = [n for n in MANDATORY if n not in newest]
    failed = [n for n, c in newest.items() if c.get("status") != "completed" or c.get("conclusion") != "success"]
    return not missing and not failed, missing + failed


def decide(pr, check_runs, contains_main, verdict, last_release_age_s, policy):
    """Pure decision for one pull request: ('merge'|'wait'|'skip', reason)."""
    if policy != "true":
        return "skip", "unattended publication is off (owner approval of the maintenance policy pending)"
    if pr.get("isCrossRepository") or pr.get("baseRefName") != "main" or not BRANCH.match(pr.get("headRefName", "")):
        return "skip", "not a maintenance pull request"
    ok, bad = checks_passed(check_runs, pr["headRefOid"])
    if not ok:
        return "wait", "mandatory CI not passed for the head commit: " + ", ".join(bad)
    if not contains_main:
        return "wait", "behind main: rebase, CI runs again"
    if not verdict["routine"]:
        return "skip", "not routine: waiting for the owner (" + "; ".join(verdict["reasons"])[:300] + ")"
    if not verdict.get("rollback") and last_release_age_s is not None and last_release_age_s < DAY_S:
        return "wait", "routine and green; waiting for the daily release window (reconsidered hourly)"
    return "merge", "routine" if not verdict.get("rollback") else f"rollback to {verdict['rollback']}"


def main():
    repo = os.environ["GITHUB_REPOSITORY"]
    policy = os.environ.get("MAINTENANCE_AUTOPUBLISH", "")
    prs = gh_json("pr", "list", "--base", "main", "--state", "open", "--limit", "50",
                  "--json", "number,headRefName,headRefOid,baseRefName,isCrossRepository,createdAt")
    last = gh_json("release", "list", "--limit", "1", "--json", "createdAt")
    age = None
    if last:
        import datetime
        age = time.time() - datetime.datetime.fromisoformat(last[0]["createdAt"].replace("Z", "+00:00")).timestamp()
    run("git", "-C", gate.ROOT, "fetch", "-q", "origin", "main")
    for pr in sorted(prs or [], key=lambda p: p["createdAt"]):
        if not BRANCH.match(pr["headRefName"]):
            continue
        head = pr["headRefOid"]
        runs = gh_json("api", f"repos/{repo}/commits/{head}/check-runs?per_page=100").get("check_runs", [])
        run("git", "-C", gate.ROOT, "fetch", "-q", "origin", head)
        contains = subprocess.run(["git", "-C", gate.ROOT, "merge-base", "--is-ancestor", "origin/main", head]).returncode == 0
        base = run("git", "-C", gate.ROOT, "merge-base", "origin/main", head).strip()
        verdict = gate.evaluate(base, head)
        action, why = decide(pr, runs, contains, verdict, age, policy)
        print(f"MAINTENANCE_RELEASE pr={pr['number']} action={action} reason={why}")
        if action != "merge":
            continue
        run("gh", "pr", "merge", str(pr["number"]), "--squash", "--match-head-commit", head, "--delete-branch")
        run("git", "-C", gate.ROOT, "fetch", "-q", "origin", "main")
        if run("git", "-C", gate.ROOT, "rev-parse", "origin/main^{tree}").strip() != run("git", "-C", gate.ROOT, "rev-parse", f"{head}^{{tree}}").strip():
            raise SystemExit("main does not hold exactly the tested tree; the release build is NOT started")
        # A merge by this workflow's token starts no workflow by itself: the release build on main is started explicitly. It runs
        # every mandatory job again; only then is the APK signed (protected 'release' environment) and published.
        run("gh", "workflow", "run", "build.yml", "--ref", "main")
        return 0
    return 0


if __name__ == "__main__":
    sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
    sys.exit(main())
