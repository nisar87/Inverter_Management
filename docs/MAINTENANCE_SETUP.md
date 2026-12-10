# Solar Master — maintenance and credentials setup (owner, one time)

Everything here is your own action; none of it has been done for you. Once done, nothing needs repeating: new phones get their
credentials from the server, diagnostics flow on their own, and the maintenance task works on its own schedule.

## 1. GitHub (public repository `nisar87/Inverter_Management`)
1. **Secrets** (already present): `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`. See
   `SECURITY_AUDIT.md` about rotating a signing password.
2. **Make the diagnostics key pair** on your computer (`pip install cryptography`, then in `tools/maintenance`):
   `python3 -m maint.keygen diag-private.pem`. It prints the public key and writes the private key to that file.
3. **Variables** (Settings → Secrets and variables → Actions → Variables):
   - `DIAG_PUBLIC_KEY` = the printed public key. From the next build on, phones can send diagnostics.
   - `MAINTENANCE_AUTOPUBLISH` — leave it **unset** until you approve the policy in section 6.
4. Settings → Code security: turn on **Secret scanning** and **Push protection**.
5. Maintenance works against `main`. Merge the accepted baseline into `main` when you decide to (your action).

Nothing secret goes into the repository, a variable, or the app: GitHub Secrets hold only the signing key.

## 2. Coordination server (credentials live here, once)
1. Node 18+; copy `server/` to `/opt/solar-master/server`; create a user `solar-master` and `/var/lib/solar-master`.
2. Passcode hash: `node hash.js '<your passcode>'`.
3. Create `/etc/solar-master/server.env`, owned by `solar-master`, **chmod 600** (the server refuses anything looser):
   ```
   PASSCODE_HASH=...
   TLS_MODE=local
   HOST_NAMES=<the server's name on your network>
   SOLAR_API_KEY=<inverter vendor key>
   TUYA_DEVICE_ID=<breaker id>
   TUYA_LOCAL_KEY=<breaker local key>
   ```
   Optional AI (section 4) is added to the same file.
4. Install `server/solar-master.service` as a systemd unit; `systemctl enable --now solar-master`.
5. **New phones:** install the APK, enroll the phone with your passcode. The server gives the inverter and breaker credentials to
   the controlling phone over the authenticated channel. Nothing is typed on the phone.

## 3. Google Drive
1. Backups: as in `GOOGLE_DRIVE_SETUP.md` (unchanged). Diagnostics and the vault use the same authorisation — no extra sign-in.
2. In the app, Data → **Diagnostics and credential vault**: "Send diagnostic reports" is on by default. Optional: **Turn on vault**
   and write down the **vault key** (different from the backup recovery key; keep the two apart).
3. **Restricted access for maintenance** (the app's Drive permission does not give Claude anything):
   - Google Cloud console, same project → IAM → Service accounts → create `solar-diagnostics-reader` (no roles) → Keys → add a
     JSON key (downloaded once).
   - In Google Drive, after the first upload, share **only** the folder `SolarMaster-diagnostics` with that service account's
     e-mail as **Viewer**. Never share `SolarMaster` (backups) or `SolarMaster-vault`.

## 4. OpenAI (server only)
Add to `server.env`: `AI_ENABLED=1`, `OPENAI_API_KEY`, `AI_MODEL`, `AI_INPUT_USD_PER_MTOK`, `AI_OUTPUT_USD_PER_MTOK`,
`AI_CAP_MICRO_USD` (see `AI_CONFIGURATION.md`). OpenAI is the only provider; the server refuses other providers' keys. The key is
never in GitHub, the APK or a phone.

## 5. Private diagnostics repository and the scheduled maintenance task
1. Create the **private** repository `nisar87/solar-master-diagnostics`. Copy
   `tools/maintenance/private-repo/.github/workflows/intake.yml` into it.
2. Its secrets: `GDRIVE_SA_JSON` = the service-account JSON key; `DIAG_PRIVATE_KEY` = the contents of `diag-private.pem`.
   Then delete both local files.
3. Every 30 minutes the intake opens new batches, drops anything credential-shaped, files them by day and updates the issue ledger.
4. **Scheduled task:** a Claude scheduled task every 6 hours with the prompt in `tools/maintenance/AGENT_PROMPT.md` and access to
   both repositories. It reviews every 6 hours for the first 15 days of use, then daily while stable (6-hourly again when problems
   recur). Ask Claude to create it; it needs your approval.

## 6. Unattended fixes (your decision)
- Every fix arrives as a pull request from `claude/maint-…` with a regression test. CI runs everything (JVM, server, emulator,
  credential scans). The **Maintenance gate** labels it `maintenance-routine` or `needs-owner-review`.
- `needs-owner-review` (never automatic): electrical safety, protection limits, switching, commands and interlocks, authority and
  enrollment, credentials, encryption, updater, diagnostics privacy, CI, dependencies and build settings, or anything large or
  without a test.
- When you set `MAINTENANCE_AUTOPUBLISH` = `true`, routine fixes that passed complete CI are merged and released through the
  normal signed build, at most one release a day. Server-only fixes produce no app release (you deploy server changes yourself).
- Until then every pull request waits for you.

## 7. A defective update
- Phones report crashes at once and, while the app is crash-looping, look for a corrected release every hour.
- Actions → **Maintenance rollback** → enter the last good tag (e.g. `v1.0.306`). It rebuilds that release's code as a new,
  higher version (Android cannot install an older version), fully tested, signed and published; the phones' updater offers it.

## 8. If the phone and the server are both lost
- Server: download the newest `vault-….smv` from `SolarMaster-vault` in Drive; on the new host, `node vault.js open vault-….smv /etc/solar-master/server.env` (type the vault key; works with a vault made
  by the phone or by the old server), then section 2. To keep a server-side copy: `node vault.js seal /etc/solar-master/server.env vault.smv`
  and upload `vault.smv` to `SolarMaster-vault` in Drive; it prints a new vault key once.
- Phone: Data → Diagnostics and credential vault → **Restore credentials** fills empty fields only.
- Either way, control of the installation is **not** restored: enroll the phones again; switching stays as it was commissioned.
