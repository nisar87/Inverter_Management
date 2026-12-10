# Autonomous maintenance and permanent configuration recovery (M01–M08) — evidence

Baseline: `487735a` (accepted, subject to live commissioning). Existing functionality unchanged; physical actuation stays
disabled (`NoActuator`); no paid service, Google account, deployment or release was activated.

| Req | Implementation | Verified by |
|---|---|---|
| M01 structured logging | `core/Diagnostics.kt` (`Diag`, `DiagEvent`, `DiagRedact`, `DiagSpool`): JSONL with time, app version/build, session, correlation id, category, code, fingerprint; redaction of registered credentials, tokens, contact details, coordinates, IPs, long hex/base64, credential-named fields; per-fingerprint rate limit with counted suppression; bounded 4 MiB spool. `data/DiagnosticsRepository.kt`: crash handler (synced before the process dies), crash-loop detection per build, update record. Hooks: inverter polling and usage sync, Tuya breaker, shared sync, device-link loop, command processing, decisions (clock, frequent switching, stale breaker), AI consultation, archive rounds and problems, vault, updater, database refreshes, workers. | `DiagnosticsTest` (redaction, context, fingerprints, rate limit, cancellation, spool bounds); `MaintenanceDeviceTest.aCrashLoopAfterAnUpdateIsReportedAtOnce` |
| M02 Drive diagnostics | `core/DiagBatch.kt`: gzip + RSA-OAEP-256/AES-256-GCM batches for the intake's public key only; own Drive folder `SolarMaster-diagnostics/<opaque id>`; every 30 min (WorkManager) and soon after a critical event (expedited, ≤ 1 per 10 min); outbox bounded (96 batches / 8 MiB, routine dropped before critical, losses reported); resumable upload, no duplicates (name + checksum, lost replies, expired sessions); retention 30 days / 1500 batches. Off unless Drive is authorised, the build carries `DIAG_PUBLIC_KEY` and the owner leaves it on. | `DiagnosticsTest` (offline, lost reply, expired session, repeated batch, withdrawn access, no key, outbox bound, retention, tamper/foreign key); `MaintenanceDeviceTest.diagnosticsAreSealedOnThePhone…`; CI cross-check: a batch sealed by the Kotlin code is opened by the Python intake |
| M03 scheduled maintenance | `tools/maintenance/maint/intake.py` (service-account read-only access to the diagnostics folder only; re-screening; de-duplication by batch and line), `triage.py` (persistent issue ledger with states, two-attempt limit, recurrence after a fix; 6 h for 15 days, then daily when stable), `AGENT_PROMPT.md`, private-repo intake workflow template. The app's Drive authorisation grants Claude nothing; access is a separate, owner-shared service account and a private repository. | `tools/maintenance/tests` (intake, ledger, schedule) |
| M04 releases | `maintenance-gate.yml` (gate from base branch; protected areas, safety wording, test required, size limit, credential scan of added lines, dependency check), `maintenance-release.yml` (only after complete CI success on the exact commit, branch contains `main`, routine, ≤ 1 release a day, `MAINTENANCE_AUTOPUBLISH` must be `true` — it is not set), `maintenance-rollback.yml` (restores a published release's tree as a new, higher build), release only when the app changed, emulator suite on maintenance branches, updater checks hourly while crash-looping. | `GateTest`, `WorkflowPolicyTest` |
| M05 credentials once | `server/env-file.js` (one chmod-600 file, refused otherwise; unknown keys and non-OpenAI providers refused; values never in errors), `solar-master.service`; GitHub Secrets hold only the signing key; enrollment provisions inverter/Tuya credentials to the controlling phone (unchanged); OpenAI key server-side only. | `server/test/maintenance.test.js` |
| M06 credential vault | `core/CredentialVault.kt` + `data/VaultRepository.kt` (phone) and `server/vault.js` (server), one format; separate vault key shown once, never stored with the vault; `SolarMaster-vault` folder, never shared; refuses and ignores authority, device credentials, commands, commissioning; restore fills empty fields only. | `CredentialVaultTest` (shared vector made by Node), `maintenance.test.js` (server recovery end to end), `MaintenanceDeviceTest` (replacement phone) |
| M07 audit | `scripts/secret_scan.py`; `SECURITY_AUDIT.md`. CI scans tree, full history, every APK. | CI log `SECRET_SCAN_SUMMARY` lines |
| M08 | Production paths above; `MAINTENANCE_SETUP.md`. | CI table below |

## CI evidence — run 48602520335, code commit `7b8e55b` (all jobs green)

| Check | Result |
|---|---|
| Credential scan | tree 0 findings, complete history 0 findings (allowlist: synthetic fixtures and the retired key, by fingerprint), APK 0 findings |
| Maintenance tools (Python) | 12/12 |
| Diagnostic format cross-check | batch sealed by the Kotlin code opened by the Python intake: ok |
| JVM | 823/823 (117 suites; new: `DiagnosticsTest` 13, `CredentialVaultTest` 4) |
| Server (Node) | 200/200 (new: `maintenance.test.js` 8) |
| Emulator | 126/126 + Room/Node 10/10 (new: `MaintenanceDeviceTest` 4); app crashes 0 |
| Room schema history | 1..17 ok (no schema change) |
| Lint | Information 1, Warning 28, all in the triaged baseline |
| Signed APK | `SolarMaster-1.0.310.apk`, versionCode 310, SHA-256 `3b67ea68aa5bed93b8a1ac4bea2c0e6acbe9a78625140818478557d9bf809e74`, 54,111,512 bytes; signer `CN=Solar Master, O=Nisar Ahmad, C=PK`, SHA-1 `faac6aaf8314114d1133ed519cc28d988ae317f3`; artifact `SolarMaster-apk` (id 16432793534, kept until 2027-03-10) |

This build carries no diagnostics key (the `DIAG_PUBLIC_KEY` variable is not set yet), so it keeps diagnostics on the phone only
until the owner completes `MAINTENANCE_SETUP.md` §1 and a new build is made.

## Not activated (needs the owner)
- `DIAG_PUBLIC_KEY`, the service account, the private diagnostics repository and its secrets; the scheduled maintenance task.
- `MAINTENANCE_AUTOPUBLISH` (unattended publication) — unset, so every maintenance pull request waits for the owner.
- No release, merge to `main`, deployment, Google access, paid AI call or physical actuation was made.
