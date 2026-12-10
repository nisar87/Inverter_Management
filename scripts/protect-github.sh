#!/usr/bin/env bash
# Audit item 1 — run ONCE by the owner on their own computer (GitHub CLI signed in as the owner). This session could not change
# repository settings itself (its GitHub access may not write settings). Nothing here prints a secret.
#
#  1. main: changes only through pull requests whose mandatory CI ("build", "android-device") passed for the exact head commit;
#     the branch must be up to date; no force-push, no deletion; the rules apply to administrators too (so to any token acting as
#     the owner, including an automated session). To merge by hand you still open a pull request.
#  2. the "release" environment: only main and the integration branch may use it, optionally only after your approval.
#  3. the signing secrets move into that environment; the repository-level copies are deleted, so no other branch, workflow or
#     maintenance session can read them.
set -euo pipefail
R=nisar87/Inverter_Management
gh api -X PUT "repos/$R/branches/main/protection" --input - <<'JSON'
{"required_status_checks":{"strict":true,"checks":[{"context":"build"},{"context":"android-device"}]},
 "enforce_admins":true,
 "required_pull_request_reviews":{"required_approving_review_count":0,"dismiss_stale_reviews":true},
 "restrictions":null,"allow_force_pushes":false,"allow_deletions":false,"required_linear_history":true}
JSON
gh api -X PUT "repos/$R/environments/release" --input - <<'JSON'
{"deployment_branch_policy":{"protected_branches":false,"custom_branch_policies":true}}
JSON
for b in main chatgpt/v2-final-integration; do
  gh api -X POST "repos/$R/environments/release/deployment-branch-policies" -f name="$b" -f type=branch >/dev/null 2>&1 || true
done
echo "Now give the signing secrets to the release environment (you are asked for each value; nothing is echoed):"
for s in KEYSTORE_BASE64 KEYSTORE_PASSWORD KEY_ALIAS KEY_PASSWORD; do
  echo "  $s"; gh secret set "$s" --env release --repo "$R"
done
read -r -p "Delete the repository-level copies now (they would stay readable by other branches)? [y/N] " a
if [ "$a" = "y" ]; then for s in KEYSTORE_BASE64 KEYSTORE_PASSWORD KEY_ALIAS KEY_PASSWORD; do gh secret delete "$s" --repo "$R"; done; fi
echo "Optional: GitHub → Settings → Environments → release → Required reviewers → add yourself, to approve each signing."
