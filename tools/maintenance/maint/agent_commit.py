"""Audit item 5: the maintenance agent's only way to write to the private repository. It commits ONLY its own new files —
ledger/events/*.json and ledger/agent/* — never the intake's files, and retries with a rebase, so the intake and the agent can run
at the same time without losing each other's updates.

  python3 -m maint.agent_commit <private repo> "<message>"
"""
import subprocess, sys, time

MINE = ["ledger/events", "ledger/agent"]
DERIVED = ["ledger/issues.json", "ledger/queue.md", "ledger/history.md"]


def git(repo, *args, check=True):
    ident = ["-c", "user.name=maintenance-agent", "-c", "user.email=maintenance@users.noreply.github.com"]
    return subprocess.run(["git", *ident, "-C", repo, *args], capture_output=True, text=True, check=check)


def commit(repo, message, attempts=5, sleep=time.sleep):
    # Derived files are recomputed by whoever reads them; the agent never publishes its local copy.
    git(repo, "checkout", "--", *[d for d in DERIVED if git(repo, "ls-files", "--error-unmatch", d, check=False).returncode == 0], check=False)
    import os
    mine = [m for m in MINE if os.path.exists(os.path.join(repo, m))]
    if mine:
        git(repo, "add", "--", *mine)
    if git(repo, "diff", "--cached", "--quiet", check=False).returncode == 0:
        return "nothing to commit"
    git(repo, "commit", "-q", "-m", message)
    for k in range(attempts):
        if git(repo, "push", "-q", check=False).returncode == 0:
            return "pushed"
        git(repo, "pull", "-q", "--rebase")
        sleep(2 * (k + 1))
    raise SystemExit("could not push the agent's ledger events")


if __name__ == "__main__":
    print(commit(sys.argv[1], sys.argv[2]))
