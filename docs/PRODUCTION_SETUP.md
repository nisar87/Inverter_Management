# Solar Master v2.0 — production setup status and owner checklist

Status date: 11 December 2026. Integration branch `chatgpt/v2-final-integration`. Nothing in this file is a secret.
A box is ticked only when it was configured **and** verified. "Owner" items need your account, a password, a key, Google
consent or a physical action; everything else was done from here.

## Why some steps are yours

The session that prepared this release can read the public repository, push branches and open pull requests. GitHub refuses it
(checked on 11 Dec) for: branch protection, environments, Actions secrets and variables, and creating repositories. Those
settings belong to the account owner, so they are grouped into one script, `scripts/owner-setup.sh`, that you run on your
own computer with the GitHub CLI signed in as `nisar87`. It never prints a secret, it checks before it changes anything that
matters, and every stage ends by reading the settings back **from GitHub** (`scripts/owner-setup.sh verify`).

## Checklist

### Phase 1 — preflight
- [x] Head `399333f` verified; CI run 48661630545 succeeded (JVM 830, server 202, Python 26, emulator 125 + 10).
- [x] release-verify: a failed install (previous release, update or fresh install) or a failed launch now fails the job
      (`RELEASE_VERIFY … install=FAILED`, guarded by `WorkflowPolicyTest`).
- [x] No actuator: `DeviceLinkRepository.actuator = NoActuator`, no other assignment. Inverter setting writes happen only from
      owner-pressed buttons (Control "manual", Tuner "restore"); nothing writes automatically.
- [x] No competing Solar Master maintenance: no scheduled task for this repository exists (other scheduled tasks belong to
      unrelated projects and do not touch it).

### Phase 2 — GitHub security
- [x] Repository is public; secret scanning and push protection are **enabled** (read from GitHub).
- [ ] **Owner:** `scripts/owner-setup.sh github` — protects `main` (pull requests only; `build` and `android-device` must pass
      on an up-to-date commit; applies to admins; linear history; no force-push or deletion) and creates the `release`
      environment limited to `main` and the integration branch, optionally with your approval required before every signing.
      Because pushes to `main` need a pull request whose checks passed, a maintenance identity cannot change the release
      workflow, security configuration or signing setup without a reviewed, green pull request.

### Phase 3 — signing
- [ ] **Owner:** `scripts/owner-setup.sh signing`. You need the **original** keystore file and its password (GitHub never
      reveals stored secret values, so they cannot be copied from the repository secrets). The script:
      checks the keystore's certificate is `109b8931…1261` before anything else; offers a new random password (PKCS12;
      the key and certificate stay the same, so updates keep working); stores the four secrets in the `release` environment;
      starts a CI run and, only if the `sign` job succeeds (it fails unless the certificate matches), offers to delete the
      repository-level copies.
- [ ] **Owner, after the first release:** `scripts/owner-setup.sh after-release` removes the integration branch from the
      `release` environment so only `main` can sign.
- **If the keystore is not available:** do not create a new one. Options: (1) find it in your backups or the computer that
      built v1.0.x; (2) if lost, the published key cannot be recovered from GitHub — a new key would mean every phone must
      uninstall and reinstall (data loss unless restored from the Drive backup). Tell me before choosing (2).

### Phase 4 — coordination server hosting
- [ ] **Owner decision.** No server is authorized or visible to this session. Recommendation (no cost, nothing exposed to the
      internet): an always-on machine on the home network — a small Linux board or an existing always-on PC running Linux —
      installed with `server/solar-master.service` (unprivileged `solar-master` user, `ProtectSystem=strict`, data only in
      `/var/lib/solar-master`, restart on failure). Phones reach it on the local network through the pinned TLS certificate;
      no port forwarding. Credentials go once into `/etc/solar-master/server.env` (chmod 600), never into GitHub or the APK.
      Tell me which machine you approve and I will give the exact install commands for it.

### Phase 5 — vault
- [ ] Blocked on Phase 4. On the server, as the `solar-master` user: `node vault.js init` (creates
      `/var/lib/solar-master/vault-state.json`; the recovery key is shown once, on the server's screen, for your password
      manager). The server then seals the vault itself every hour; phones keep only the ciphertext (`VaultCopy`). Recovery:
      `node vault.js open <vault.smv> <new env file>` with the key on standard input.

### Phase 6 — Google Drive
- [ ] **Owner (Google consent):** follow `GOOGLE_DRIVE_SETUP.md` — dedicated project, Drive API, consent screen, Android OAuth
      client for `pk.nisar.solarmaster` with certificate SHA-1 of the release key, scope `drive.file`; a service account with
      **view** access to the `SolarMaster-diagnostics` folder only. The Drive API has no charge; do not enable billing.

### Phase 7 — private diagnostics repositories and maintenance identity
- [ ] **Owner:** `scripts/owner-setup.sh diagnostics` — creates private `solar-master-intake` and `solar-master-ledger`, pushes
      the intake workflow and an empty ledger, makes the diagnostics key pair (private key straight into the intake secret,
      public key into `DIAG_PUBLIC_KEY`), pins the reviewed tools commit, and sets `GDRIVE_SA_JSON` and
      `LEDGER_PUSH_TOKEN` (fine-grained token: ledger repository only, contents read/write).
- [ ] **Not achievable here — restricted maintenance identity.** A scheduled Claude task acts with the GitHub access of the
      account that runs it; this session cannot create a separate GitHub identity limited to "branches and PRs here,
      read-only intake, write ledger, nothing else", and cannot prove such limits with negative tests. Per your instruction,
      **unattended publication stays disabled** until such an identity exists (for example a dedicated GitHub machine user
      or GitHub App with exactly those repository permissions, created by you).

### Phase 8 — first production release
- [x] Pull request from the integration branch to `main` opened (draft until Phases 2–3 are verified).
- [ ] Merge only after `owner-setup.sh verify` shows protection and the environment, and CI is green; squash-merge through the
      protected process. `main` then builds, signs, verifies (certificate, package, versionCode, checksum, install and update
      over v1.0.37) and publishes. v1.0.37 stays marked as **not** a rollback target after the schema migration.

### Phases 9–14 — need the real phone, server and Drive
- [ ] Enrollment, live diagnostics path, real archive and vault uploads, observation of real readings: none can be claimed from
      emulator or fake-service tests. They start after Phases 4–8.
- [ ] Scheduled maintenance task and `MAINTENANCE_AUTOPUBLISH=true`: **not created / not set** (Phase 7 limitation).
- [x] Electrical control stays off: no breaker switching, inverter changes or charge-current changes; Tuya schedules and
      protections are untouched. AI never issues commands.

### Phase 13 — OpenAI (prepared, not enabled)
- Provider: OpenAI only. Suggested model `gpt-5-mini`: published price 0.25 USD per million input tokens and 2.00 USD per
  million output tokens (check https://openai.com/api/pricing before enabling; prices change).
- With `AI_CONFIGURATION.md`'s sizes (≈3 900 input + 900 output tokens per consultation): about 0.003 USD each, about
  0.08 USD for a typical month (30 consultations), about 1.20 USD in the worst case (420). A monthly cap of 2 USD is ample.
- Enabling needs your separate approval and your API key entered on the server (`AI_MODEL`, `AI_INPUT_USD_PER_MTOK`,
  `AI_OUTPUT_USD_PER_MTOK`, the cap). No paid request has been made.

## Order for you

1. `scripts/owner-setup.sh github` (2 minutes).
2. `scripts/owner-setup.sh signing` (needs the keystore; about 45 minutes of CI waiting).
3. Tell me — I verify from GitHub and merge the release pull request; the release publishes itself.
4. `scripts/owner-setup.sh after-release`.
5. Choose the server machine; Google console steps; `scripts/owner-setup.sh diagnostics`.
6. Install the APK on your phone and enroll; then live verification can begin.

## Status on 2026-12-11 (read back from GitHub and the running systems; nothing here is assumed)
Done and verified
- [x] Repository public. Secret scanning and push protection on. `main` protected: pull request, checks `build` and `android-device`, strict, admins, linear history, no force-push or deletion.
- [x] Signing secrets exist only in the `release` environment (main only, one reviewer). No repository-level secrets. Signing certificate SHA-256 `109b8931480ae4f957462ffb9ad4fb77f2b947415c4d1d2d2b3f3d0540471261`.
- [x] v2.0 merged by pull request #1 and published as release v1.0.368 (signing, release-verify and publish all passed).
- [x] Diagnostics repositories `solar-master-intake` and `solar-master-ledger` are private. Public key set; reviewed intake tools pinned.
- [x] Free Google Cloud project `solar-master-server` with a $1 budget alert and an idle e2-micro VM (Standard 10 GB disk). Nothing installed on it yet.
- [x] Backup setup fixed (progress message, detailed setup logs, "Make a new recovery key"); front page shortened; settings grouped. See the redesign branch.

Not done (and why)
- [ ] First real diagnostics upload, reader keys `GDRIVE_SA_JSON` and `LEDGER_PUSH_TOKEN`: need the owner to create them. Nothing depends on them until the first upload.
- [ ] Server install and phone-through-server: script and guide are ready (`server/deploy/bootstrap-debian.sh`, `docs/SERVER_FREE_VM.md`). The owner types every secret on the server.
- [ ] Paid AI: OFF everywhere. No key entered. Needs the owner's separate approval of spending, a Claude Console key, and an allowance authorized in the server dashboard.
- [ ] Real Drive backup/restore on a phone, real provider call, real credit eligibility, phone visual and accessibility review: not provable without live services.
- [ ] Scheduled maintenance with publishing: not created. `MAINTENANCE_AUTOPUBLISH` unset. A read-only diagnostics reader task exists and cannot change code or settings.
- Electrical control stays off (`NoActuator`).
