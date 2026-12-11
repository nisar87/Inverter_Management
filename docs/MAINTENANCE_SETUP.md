# Solar Master — maintenance and credentials setup (owner, one time)

Everything here is your own action; none of it has been done for you. Once done nothing needs repeating: new phones get their
credentials from the server, the server's credential vault is kept in Drive by the controlling phone, diagnostics flow by
themselves, and the maintenance task works on its own schedule. Unattended releases stay off until section 7.

## 1. Protect releases (GitHub, public repository)
Run `scripts/protect-github.sh` once on your computer (GitHub CLI signed in as you). It:
- protects `main`: changes only by pull request with passing `build` and `android-device` for the exact commit, up to date with
  `main`, no force-push or deletion, rules applied to administrators as well (so also to any automated session acting for you);
- creates the `release` environment, usable only from `main` and `chatgpt/v2-final-integration`;
- asks you for the four signing secrets (`KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`) and stores them in
  that environment, then offers to delete the repository-level copies. **Do delete them**: only then can no other branch, workflow
  or maintenance session read the signing key. Optionally add yourself as required reviewer of the `release` environment.

From now on CI builds and tests an **unsigned** release; the separate `sign` job signs exactly that tested file after every
mandatory job passed and checks it carries your certificate (SHA-256 `109b8931…1261`). Then `release-verify` installs the **signed
release APK itself** on an emulator — fresh, and as an update over the latest published release (it must have the same certificate
and a lower version) — and only after that can `publish` create a release, on `main` only. The emulator test suite and the
update/rollback data check run **debug** builds; `release-verify` is the check of the real release file.

### First v2.0 release (from `main`)
`main` still holds v1.0.37 (database version 1, no exported schemas), and its history is unrelated to this branch's; the
integration branch therefore carries a merge of `main` that keeps this branch's files unchanged, so a pull request can be made.
1. Run `scripts/protect-github.sh` (above).
2. Open a pull request from `chatgpt/v2-final-integration` to `main`; wait for `build` and `android-device` (they include the update
   from v1.0.37's database to the current one) and squash-merge it yourself.
3. The run on `main` builds, tests, signs (your approval if you added yourself as reviewer), runs `release-verify` against v1.0.37
   and publishes v1.0.<run>. Phones on v1.0.37 see it in Settings → Updates.
Also: Settings → Code security → turn on **Secret scanning** and **Push protection**. See `SECURITY_AUDIT.md` about rotating a
signing password.

## 2. Coordination server (credentials live here, once)
1. Node 18+; copy `server/` to `/opt/solar-master/server`; create user `solar-master` and `/var/lib/solar-master`.
2. `node hash.js '<your passcode>'` for `PASSCODE_HASH`.
3. `/etc/solar-master/server.env`, owned by `solar-master`, **chmod 600** (anything looser is refused):
   ```
   PASSCODE_HASH=...
   TLS_MODE=local
   HOST_NAMES=<the server's name on your network>
   SOLAR_API_KEY=<inverter vendor key>
   TUYA_DEVICE_ID=<breaker id>
   TUYA_LOCAL_KEY=<breaker local key>
   ```
   Optional AI (section 4) goes into the same file.
4. Credential vault: `sudo -u solar-master env VAULT_STATE_FILE=/var/lib/solar-master/vault-state.json node vault.js init` — the same
   file the unit's `Environment=VAULT_STATE_FILE=` names (also the default of the CLI and the server).
   **Write down the vault key it prints** and keep it away from the phone, from Drive and from the backup recovery key.
5. Install `server/solar-master.service`; `systemctl enable --now solar-master`.
6. **New phones:** install the APK and enroll the phone with your passcode. The server gives the inverter and breaker credentials
   to the controlling phone over the authenticated channel. Nothing is typed on the phone.

The server re-seals the vault whenever its configuration changes. The controlling phone stores it in Drive
(`SolarMaster-vault/<installation>/`) once a day when it changed; it cannot read it, never restores from it, and never replaces a
newer copy.

## 3. Google Drive
1. Backups: as in `GOOGLE_DRIVE_SETUP.md`. Diagnostics and the vault copy use the same authorisation.
2. In the app, Data → **Diagnostics and credential vault**: "Send diagnostic reports" is on by default; the vault line shows when
   the server's vault was last stored.
3. Restricted access for maintenance (the app's Drive permission gives Claude nothing):
   - Google Cloud console, same project → IAM → Service accounts → create `solar-diagnostics-reader` (no roles) → Keys → add a JSON key.
   - In Drive, after the first upload, share **only** `SolarMaster-diagnostics` with that account's e-mail as **Viewer**. Never
     share `SolarMaster` (backups) or `SolarMaster-vault`.

## 4. OpenAI (server only)
Add to `server.env`: `AI_ENABLED=1`, `OPENAI_API_KEY`, `AI_MODEL`, `AI_INPUT_USD_PER_MTOK`, `AI_OUTPUT_USD_PER_MTOK`,
`AI_CAP_MICRO_USD` (see `AI_CONFIGURATION.md`). OpenAI is the only provider; other providers' keys are refused. The key is in the
vault (encrypted), never in GitHub, the APK or a readable form on any phone.

## 5. Diagnostics key and the two private repositories
1. On your computer (`tools/maintenance`, Python with `pip install --require-hashes --only-binary=:all: -r requirements-intake.txt`):
   `python3 -m maint.keygen diag-private.pem`. It prints the public key.
2. Public repository → Actions **variable** `DIAG_PUBLIC_KEY` = that public key (the next build can then send diagnostics).
3. Create two **private** repositories: `nisar87/solar-master-intake` (copy `tools/maintenance/private-repo/.github/workflows/intake.yml`
   into it) and `nisar87/solar-master-ledger` (empty; no secrets, no workflows).
4. Create a fine-grained token with **Contents: read and write** on `solar-master-ledger` only. In `solar-master-intake`, add the
   **secrets** `GDRIVE_SA_JSON` (service-account key), `DIAG_PRIVATE_KEY` (contents of `diag-private.pem`) and `LEDGER_PUSH_TOKEN`
   (that token). Delete the local files.
5. Give the maintenance task write access to `solar-master-ledger` and **read-only** access to `solar-master-intake`: it can download
   the diagnostics store but cannot change the intake workflow, add one, or start it, so it can never reach those secrets.
6. `solar-master-intake` **variables** — the code you reviewed: `INTAKE_TOOLS_COMMIT` = a full commit id of this repository, and `INTAKE_TOOLS_TREE`
   = `git rev-parse <commit>:tools/maintenance` (every CI log prints both as `INTAKE_TOOLS_TREE …`). The intake refuses to give the
   keys to any other code; update the two values only after reviewing a change.
7. Every 30 minutes the intake verifies each batch (phone signature, name, time, content digest, every line's schema), files new
   lines in a store outside Git that holds at most 30 days of lines (older store copies are deleted each run; the store expires after
   31 days if the intake stops), and updates the sanitized ledger in `solar-master-ledger`.

## 6. Scheduled maintenance task
A Claude scheduled task every 6 hours with the prompt in `tools/maintenance/AGENT_PROMPT.md` and access to both repositories. It
reviews 6-hourly for the first 15 days of actual use, then daily only while diagnostics arrive daily without unresolved errors;
missing diagnostics or recurring errors bring back the 6-hour rhythm. Ask Claude to create it; it needs your approval.

## 7. Unattended fixes (your decision)
- Every fix arrives as a pull request from `claude/maint-…` with a regression test; CI runs everything, including an update and a
  rollback check on the emulator over a used installation.
- Only a short allowlist can ever be routine: tests, documentation, texts and images, and presentation-only screens. Everything
  else — battery, charging, decisions, switching, authority, credentials, security, CI, dependencies, build settings, new kinds of
  files — waits for your review.
- With `MAINTENANCE_AUTOPUBLISH` = `true`, routine fixes whose complete CI passed are merged (the merged tree must equal the tested
  tree) and released through the normal signed build, at most one a day; a delayed one is reconsidered every hour.

## 8. A defective update
- Phones report crashes at once and, while crash-looping, look for a corrected release every hour.
- Actions → **Maintenance rollback** → the last good tag. It refuses a release that cannot open the databases in use, prepares a
  `claude/rollback-…` branch with that release's app and server code, runs the complete CI including the rollback check over a used
  installation, and opens a pull request. It is published as a new, higher version through section 7 or by you. (Releases made
  before this version were built with the old pipeline; roll back only to releases made by this one.)

## 9. If the phone and the server are both lost
1. Download the newest `vault-….smv` from `SolarMaster-vault` in Drive.
2. On the new server, before its first start: `sudo -u solar-master env TLS_DIR=/var/lib/solar-master/tls node vault.js open
   vault-….smv /etc/solar-master/server.env` and type the vault key. Every credential (inverter, breaker, passcode hash, OpenAI and
   AI settings) is back, and so is the installation's **identity** (`installation-id` in the TLS directory). Then section 2 from step 4
   (a new `vault.js init`, which shows a new vault key).
3. At start-up the server makes a **new** TLS key and a **new, empty** authority journal for the same installation. Pair the phones
   again from the new QR (compare the new fingerprint): they continue under the same installation, so their Drive archives and the
   learned knowledge stay recoverable. No authority, pending command or commissioning approval comes from the vault; switching stays
   as it was commissioned.
