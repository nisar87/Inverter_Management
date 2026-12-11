#!/usr/bin/env bash
# Solar Master — the owner's one-time GitHub setup, in stages. Run on YOUR computer, signed in to the GitHub CLI as the owner
# (`gh auth login`). Needs: gh, git, python3 with the `cryptography` package, a JDK (keytool), openssl.
# Nothing here prints a secret. Values you are asked for are read without echo and handed straight to `gh secret set`.
# Read each stage before running it. Every stage can be run again safely.
#
#   scripts/owner-setup.sh github        protect main, create the release environment, confirm the settings from GitHub
#   scripts/owner-setup.sh signing       check YOUR keystore is the release key, (optionally) new password, environment secrets,
#                                        prove a signing run works with them, then remove the repository-level copies
#   scripts/owner-setup.sh diagnostics   create the two private repositories, the diagnostics key pair, variables and secrets
#   scripts/owner-setup.sh verify        print the current settings as GitHub reports them (no changes)
#   scripts/owner-setup.sh after-release remove the integration branch's access to the release environment
set -euo pipefail
R=nisar87/Inverter_Management
OWNER=nisar87
INTEGRATION=chatgpt/v2-final-integration
EXPECTED_CERT=109b8931480ae4f957462ffb9ad4fb77f2b947415c4d1d2d2b3f3d0540471261
HERE=$(cd "$(dirname "$0")/.." && pwd)

need() { command -v "$1" >/dev/null || { echo "Missing: $1"; exit 1; }; }
say() { printf '\n== %s\n' "$*"; }
ask() { local a; read -r -p "$1 [y/N] " a; [ "$a" = y ] || [ "$a" = Y ]; }
secret_prompt() { local v; read -r -s -p "$1: " v; echo >&2; printf '%s' "$v"; }

[ "$(gh api user -q .login)" = "$OWNER" ] || { echo "Sign in to the GitHub CLI as $OWNER first (gh auth login)."; exit 1; }

stage_github() {
  say "Protect main (pull requests only; build and android-device must pass on the exact, up-to-date commit; applies to admins)"
  gh api -X PUT "repos/$R/branches/main/protection" --input - >/dev/null <<'JSON'
{"required_status_checks":{"strict":true,"checks":[{"context":"build"},{"context":"android-device"}]},
 "enforce_admins":true,
 "required_pull_request_reviews":{"required_approving_review_count":0,"dismiss_stale_reviews":true},
 "restrictions":null,"allow_force_pushes":false,"allow_deletions":false,"required_linear_history":true}
JSON
  say "Release environment: only main and the integration branch may deploy to it"
  gh api -X PUT "repos/$R/environments/release" --input - >/dev/null <<'JSON'
{"deployment_branch_policy":{"protected_branches":false,"custom_branch_policies":true}}
JSON
  for b in main "$INTEGRATION"; do
    gh api -X POST "repos/$R/environments/release/deployment-branch-policies" -f name="$b" -f type=branch >/dev/null 2>&1 || true
  done
  if ask "Also require YOUR approval before every signing run (recommended)?"; then
    id=$(gh api user -q .id)
    gh api -X PUT "repos/$R/environments/release" --input - >/dev/null <<JSON
{"deployment_branch_policy":{"protected_branches":false,"custom_branch_policies":true},"reviewers":[{"type":"User","id":$id}]}
JSON
  fi
  stage_verify
}

stage_signing() {
  need keytool; need openssl
  say "Your ORIGINAL release keystore is needed (GitHub never shows a secret's value). A new certificate is never made."
  read -r -p "Path to the keystore file: " KS
  [ -f "$KS" ] || { echo "No such file. See docs/PRODUCTION_SETUP.md, 'If the keystore is not available'."; exit 1; }
  KS_PW=$(secret_prompt "Keystore password" | tr -d '\r\n'); export KS_PW
  [ -n "$KS_PW" ] || { echo "No password entered. Nothing changed."; exit 1; }
  # keytool's own error text never contains the password; it is shown so a failure is never silent.
  LIST=$(keytool -list -keystore "$KS" -storepass:env KS_PW 2>&1) || {
    echo "keytool could not open the keystore: $(printf '%s' "$LIST" | grep -m1 -i 'error' || printf '%s' "$LIST" | head -1)"
    echo "Usually this means the password does not belong to this keystore. Nothing changed."; exit 1; }
  ALIAS=$(printf '%s\n' "$LIST" | awk -F, '/PrivateKeyEntry/{print $1}' | head -1 | tr -d '\r')
  [ -n "$ALIAS" ] || { echo "The file holds no private key. Nothing changed."; exit 1; }
  certof() { keytool -list -v -keystore "$1" -storepass:env KS_PW -alias "$ALIAS" 2>&1 | grep -m1 'SHA256:' | sed 's/.*SHA256: *//' | tr -d ': \r' | tr 'A-F' 'a-f' || true; }
  cert=$(certof "$KS")
  [ "$cert" = "$EXPECTED_CERT" ] || { echo "This keystore is NOT the release key (certificate ${cert:-unreadable}). Nothing changed."; exit 1; }
  echo "Keystore verified: alias found, certificate SHA-256 matches the published releases."
  KTYPE=$(printf '%s\n' "$LIST" | grep -m1 'Keystore type' | sed 's/.*: *//' | tr -d '\r' | tr 'a-z' 'A-Z' || true)
  KEY_PW="$KS_PW"
  if [ "$KTYPE" != PKCS12 ]; then KEY_PW=$(secret_prompt "Key password for alias $ALIAS (Enter if the same as the keystore password)"); KEY_PW=${KEY_PW:-$KS_PW}; fi
  WORK=$(mktemp -d); chmod 700 "$WORK"; trap 'rm -rf "$WORK"' EXIT
  cp "$KS" "$WORK/release.keystore"
  NEW_PW="$KS_PW"
  if [ "$KTYPE" = PKCS12 ] && ask "Give the keystore a NEW long random password (recommended; the key and certificate stay the same)?"; then
    NEW_PW=$(openssl rand -base64 33 | tr -d '/+=\n' | cut -c1-40); export NEW_PW
    keytool -storepasswd -keystore "$WORK/release.keystore" -storepass:env KS_PW -new:env NEW_PW >/dev/null
    export KS_PW="$NEW_PW"; KEY_PW="$NEW_PW"
    cert2=$(certof "$WORK/release.keystore")
    [ "$cert2" = "$EXPECTED_CERT" ] || { echo "Unexpected: certificate changed. Nothing uploaded."; exit 1; }
    cp "$WORK/release.keystore" "$KS.new-password"
    echo "Saved the re-protected keystore as $KS.new-password. The new password is shown ONCE now, on this computer only."
    echo "Put it into your password manager with the keystore. Press Enter to show it; it is cleared afterwards."
    read -r _; printf '%s\n' "$NEW_PW"; read -r -p "Recorded it? Press Enter to clear the screen." _; printf '\033c' || true
  fi
  say "Environment secrets (release environment only)"
  base64 < "$WORK/release.keystore" | tr -d '\n' | gh secret set KEYSTORE_BASE64 --env release --repo "$R"
  printf '%s' "$NEW_PW" | gh secret set KEYSTORE_PASSWORD --env release --repo "$R"
  printf '%s' "$KEY_PW" | gh secret set KEY_PASSWORD --env release --repo "$R"
  printf '%s' "$ALIAS" | gh secret set KEY_ALIAS --env release --repo "$R"
  unset KS_PW NEW_PW KEY_PW
  say "Proving the environment secrets: a full CI run on $INTEGRATION must sign with the expected certificate"
  gh workflow run build.yml --repo "$R" --ref "$INTEGRATION"; sleep 15
  run=$(gh run list --repo "$R" --workflow build.yml --branch "$INTEGRATION" --event workflow_dispatch --limit 1 --json databaseId -q '.[0].databaseId')
  echo "Waiting for run $run (about 40 minutes; approve the 'release' deployment in GitHub if you required approval)..."
  gh run watch "$run" --repo "$R" --exit-status >/dev/null || true
  job=$(gh api "repos/$R/actions/runs/$run/jobs" -q '.jobs[]|select(.name=="sign")|.id')
  # The sign job fails unless the signed file carries certificate $EXPECTED_CERT (build.yml), and environment secrets
  # take precedence over repository secrets of the same name, so a successful sign job proves the environment copies.
  if [ -n "$job" ] && [ "$(gh api "repos/$R/actions/jobs/$job" -q .conclusion)" = success ]; then
    echo "Signing with the environment secrets works (run $run)."
    if ask "Delete the repository-level signing secrets now (so no other branch or workflow can read them)?"; then
      for s in KEYSTORE_BASE64 KEYSTORE_PASSWORD KEY_ALIAS KEY_PASSWORD; do gh secret delete "$s" --repo "$R" || true; done
    fi
  else
    echo "The signing job did not succeed with the expected certificate; repository-level secrets were NOT deleted. Run $run."
  fi
  stage_verify
}

stage_diagnostics() {
  need python3; python3 -c "import cryptography" 2>/dev/null || { echo "pip install cryptography first"; exit 1; }
  say "Private repositories"
  for repo in solar-master-intake solar-master-ledger; do
    gh repo view "$OWNER/$repo" >/dev/null 2>&1 || gh repo create "$OWNER/$repo" --private --description "Solar Master ${repo#solar-master-} (private)" >/dev/null
    [ "$(gh api "repos/$OWNER/$repo" -q .visibility)" = private ] || { echo "$repo is not private: stopping"; exit 1; }
  done
  WORK=$(mktemp -d); chmod 700 "$WORK"; trap 'rm -rf "$WORK"' EXIT
  say "Repository contents (intake workflow; empty ledger)"
  git -C "$WORK" clone -q "https://github.com/$OWNER/solar-master-intake.git" intake 2>/dev/null || { mkdir -p "$WORK/intake"; git -C "$WORK/intake" init -q -b main; git -C "$WORK/intake" remote add origin "https://github.com/$OWNER/solar-master-intake.git"; }
  mkdir -p "$WORK/intake/.github/workflows"; cp "$HERE/tools/maintenance/private-repo/.github/workflows/intake.yml" "$WORK/intake/.github/workflows/"
  printf '# Solar Master intake\nPrivate. Holds the diagnostics intake workflow and its secrets. See docs/MAINTENANCE_SETUP.md in nisar87/Inverter_Management.\n' > "$WORK/intake/README.md"
  git -C "$WORK/intake" add -A; git -C "$WORK/intake" -c user.name="$OWNER" -c user.email="$OWNER@users.noreply.github.com" commit -q -m "Intake workflow" || true
  git -C "$WORK/intake" push -q -u origin HEAD:main
  git -C "$WORK" clone -q "https://github.com/$OWNER/solar-master-ledger.git" ledger 2>/dev/null || { mkdir -p "$WORK/ledger"; git -C "$WORK/ledger" init -q -b main; git -C "$WORK/ledger" remote add origin "https://github.com/$OWNER/solar-master-ledger.git"; }
  mkdir -p "$WORK/ledger/ledger/events"; touch "$WORK/ledger/ledger/events/.keep"
  printf '# Solar Master ledger\nPrivate, no secrets, no workflows. Sanitized issue ledger written by the intake and the maintenance task.\n' > "$WORK/ledger/README.md"
  git -C "$WORK/ledger" add -A; git -C "$WORK/ledger" -c user.name="$OWNER" -c user.email="$OWNER@users.noreply.github.com" commit -q -m "Ledger" || true
  git -C "$WORK/ledger" push -q -u origin HEAD:main
  say "Diagnostics key pair (private key goes straight into the intake repository's secret; the file is deleted)"
  if gh secret list --repo "$OWNER/solar-master-intake" | grep -q '^DIAG_PRIVATE_KEY' && ! ask "A diagnostics key exists. Replace it (phones on the old build keep sending batches the intake can no longer open)?"; then
    echo "Keeping the existing key pair."
  else
    (cd "$HERE/tools/maintenance" && python3 -m maint.keygen "$WORK/diag-private.pem" | tail -1) > "$WORK/diag-public.txt"
    gh secret set DIAG_PRIVATE_KEY --repo "$OWNER/solar-master-intake" < "$WORK/diag-private.pem"
    gh variable set DIAG_PUBLIC_KEY --repo "$R" --body "$(cat "$WORK/diag-public.txt")"
    rm -f "$WORK/diag-private.pem"
  fi
  say "Reviewed intake code pin"
  read -r -p "Commit of $R whose tools/maintenance you reviewed (Enter = current main): " C
  git -C "$HERE" fetch -q origin
  C=${C:-$(git -C "$HERE" rev-parse origin/main)}
  T=$(git -C "$HERE" rev-parse "$C:tools/maintenance")
  gh variable set INTAKE_TOOLS_COMMIT --repo "$OWNER/solar-master-intake" --body "$(git -C "$HERE" rev-parse "$C")"
  gh variable set INTAKE_TOOLS_TREE --repo "$OWNER/solar-master-intake" --body "$T"
  say "Google service-account key (VIEW access to SolarMaster-diagnostics only)"
  read -r -p "Path to the service account's JSON key (Enter to skip for now): " SA
  if [ -n "$SA" ]; then gh secret set GDRIVE_SA_JSON --repo "$OWNER/solar-master-intake" < "$SA"; echo "Set. Delete the downloaded file now."; fi
  say "Ledger write token (fine-grained: repository solar-master-ledger only, Contents: read and write)"
  if ask "Paste it now?"; then gh secret set LEDGER_PUSH_TOKEN --repo "$OWNER/solar-master-intake"; fi
  stage_verify
}

stage_after_release() {
  say "Remove the integration branch from the release environment"
  id=$(gh api "repos/$R/environments/release/deployment-branch-policies" -q ".branch_policies[]|select(.name==\"$INTEGRATION\")|.id")
  [ -n "$id" ] && gh api -X DELETE "repos/$R/environments/release/deployment-branch-policies/$id" && echo "Removed."
  stage_verify
}

stage_verify() {
  say "As GitHub reports it now"
  gh api "repos/$R" -q '"visibility: \(.visibility); secret scanning: \(.security_and_analysis.secret_scanning.status); push protection: \(.security_and_analysis.secret_scanning_push_protection.status)"'
  gh api "repos/$R/branches/main/protection" -q '"main: checks=\([.required_status_checks.checks[].context]|join(",")) strict=\(.required_status_checks.strict) admins=\(.enforce_admins.enabled) PR=\(.required_pull_request_reviews!=null) force-push=\(.allow_force_pushes.enabled) deletion=\(.allow_deletions.enabled)"' 2>/dev/null || echo "main: NOT protected"
  gh api "repos/$R/environments/release" -q '"release environment: custom branches=\(.deployment_branch_policy.custom_branch_policies) reviewers=\([.protection_rules[]?|select(.type=="required_reviewers")]|length)"' 2>/dev/null || echo "release environment: missing"
  gh api "repos/$R/environments/release/deployment-branch-policies" -q '"  allowed branches: \([.branch_policies[].name]|join(", "))"' 2>/dev/null || true
  echo "release environment secrets: $(gh secret list --env release --repo "$R" --json name -q '[.[].name]|join(", ")' 2>/dev/null)"
  echo "repository-level secrets: $(gh secret list --repo "$R" --json name -q '[.[].name]|join(", ")')"
  echo "variables: $(gh variable list --repo "$R" --json name -q '[.[].name]|join(", ")')"
  for repo in solar-master-intake solar-master-ledger; do
    v=$(gh api "repos/$OWNER/$repo" -q .visibility 2>/dev/null) || { echo "$repo: not created yet"; continue; }
    echo "$repo: $v; secrets: $(gh secret list --repo "$OWNER/$repo" --json name -q '[.[].name]|join(", ")' 2>/dev/null); variables: $(gh variable list --repo "$OWNER/$repo" --json name -q '[.[].name]|join(", ")' 2>/dev/null)"
  done
}

case "${1:-}" in
  github) stage_github ;; signing) stage_signing ;; diagnostics) stage_diagnostics ;; verify) stage_verify ;; after-release) stage_after_release ;;
  *) sed -n '2,14p' "$0"; exit 2 ;;
esac
