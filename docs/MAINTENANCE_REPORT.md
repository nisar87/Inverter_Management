# Autonomous maintenance and permanent configuration recovery — evidence and traceability

Baseline: `487735a` (accepted, subject to live commissioning). Package M01–M08: `7e28945`…`093bbd9`. Audit of `093bbd9`
(11 December): fixed in `c6e525a`, `9926f06` and the documentation commit that follows. Existing functionality unchanged;
physical actuation stays disabled (`NoActuator`); no paid service, Google account, live credential, deployment, merge to `main`
or release was used or activated.

## Audit findings → fixes → regression tests

| # | Finding | Fix (production code) | Regression tests |
|---|---|---|---|
| 1.1 | Signing secrets reached every branch's build and test steps | `build.yml`: `build` and `android-device` have no secrets and `contents: read`; the release is built and tested **unsigned**; only the `sign` job (environment `release`, `main` and the integration branch, `needs: [build, android-device]`, no checkout, no repository code) signs; `screenshots.yml` no longer loads the key; `app/build.gradle.kts` signs only when a local keystore is given | `WorkflowPolicyTest#test_only_the_sign_job_sees_the_signing_key_after_all_mandatory_jobs` |
| 1.2 | `main` not protected | `scripts/protect-github.sh` (owner): PR-only with mandatory `build`/`android-device`, up to date, admins included, no force-push or deletion; the release environment; secrets moved into it. CI reports `MAIN_PROTECTED` each run. Rollback and release never push to `main` | `WorkflowPolicyTest#test_release_and_rollback_never_write_main_directly` |
| 1.3 | Incomplete protected-file list | `maint/gate.py` is now fail-closed: routine only if **every** changed file is on an allowlist (tests, docs, strings, images, presentation-only screens minus a denylist); all of `core/`, `data/`, `service/`, `server/`, build, CI, tooling, new kinds of files, deletions, renames and binaries need the owner; battery/charge/authority/security wording in added lines also does | `GateTest` (4 tests, 20 protected paths) |
| 1.4 | Exact tested code must be what is published | `sign` verifies the SHA-256 of the unsigned file from the tested build and the owner's certificate; `maint/release.py` requires successful `build` **and** `android-device` for the exact head commit (newest run of each), the head to contain `main`, and checks after the merge that `main`'s tree equals the tested tree; `main` is tested again before signing | `ReleaseDecisionTest` |
| 1.5 | Delayed routine releases were never reconsidered | `maintenance-release.yml` also runs hourly (`schedule`) and on demand; `release.py` re-evaluates every open maintenance pull request | `ReleaseDecisionTest#test_the_daily_limit_delays_but_a_later_run_publishes…` |
| 2.1 | Rollback restored an old tree onto `main` before verification | `maintenance-rollback.yml` builds a `claude/rollback-<tag>-<run>` branch (release's app and server code, current CI and tooling), starts its complete CI and opens a pull request; published only through the gate or by the owner | `WorkflowPolicyTest#test_release_and_rollback_never_write_main_directly` |
| 2.2 | Database, migration, intelligence and commissioning compatibility | `maint/rollback_check.py`: same newest schema version and identity hash for every Room database, else refused (gate and rollback workflow); destructive fallback stays forbidden | `RollbackSchemaTest` (2) |
| 2.3 | Rollback tested only on an empty database | `scripts/upgrade-check.sh`, `upgrade_fixture.py`, `upgrade-checks-ci.sh`: on the emulator, the base app is used with every table filled (databases created exactly as Room creates them) and settings markers, then the other build is installed over it — both **update** (base → this build) and **rollback** (this build → base); it must start without a crash and lose no row, schema version or setting. Base: `main` for maintenance/rollback branches, the previous release on `main`, `487735a` otherwise | CI lines `UPGRADE_CHECK … result=PASSED` |
| 3.1 | Vault not bound to an installation | `server/vault.js` v2: installation (`inst-<TLS id>` or `origin-<hash>`, the phone's own scope) and sequence are authenticated (AAD); a relabelled or replayed vault does not open | `maintenance.test.js#vault round trip…relabelled installation or sequence…` |
| 3.2 | Restored credentials could enable polling/autonomy before enrollment | The phone no longer restores from a vault at all (`CredentialVault`, restore UI removed). Credentials reach phones only by enrollment from the server | removed code path; `MaintenanceDeviceTest#theControllerKeepsTheServerVault…` |
| 3.3 | Unrelated phones, installations or viewers could overwrite vaults | Server sends the sealed vault only to the healthy controller; `VaultCopy.store` stores only a vault of the phone's own authenticated installation and only if newer than every stored copy | `maintenance.test.js#only the healthy controller receives…`, `VaultCopyTest#onlyANewerVaultOfThisInstallationIsStored` |
| 3.4 | Interruptions during creation, recovery and updates | Server state and restored configuration written atomically (temporary file, fsync, rename, directory fsync); restore never overwrites an existing file; Drive copies are new verified files, older ones removed only afterwards, newest three kept | `maintenance.test.js#the server re-seals only…`, `#phone and server both replaced…`; `VaultCopyTest#anInterruptedUpload…`; device test with a dropped connection |
| 3.5 | Server configuration incl. OpenAI recovered without exposing it | The server is the vault's only author and includes every server setting; phones carry ciphertext only; maintenance has no access to the vault folder or key | `maintenance.test.js#only the healthy controller…` (no OpenAI key in the response) |
| 3.6 | Replacing server and phone must not need every key again | One vault file + one key → complete `server.env`; new phone enrolls and receives credentials | `maintenance.test.js#phone and server both replaced: one vault file and one key restore every credential…` |
| 4.1 | `drain()` deleted segments before the batch was durable | `DiagSpool.snapshot()`/`commit()`: segments are closed, the sealed batch is written durably (`durableWrite`), and only then deleted; an interruption repeats lines at worst (intake de-duplicates) | `DiagnosticsTest#aSealInterruptedBeforeTheBatchIsStoredLosesNoLine`, `#anUnfinishedCommitOnlyRepeatsLinesNeverLosesThem` |
| 4.2 | Critical reports lost under interruption or storage pressure | Separate critical spool with its own budget (routine volume cannot evict it); critical lines synced at once; loss counters for spool and outbox persisted and reported; outbox drops routine before critical | `#routineVolumeNeverPushesOutACrashReport…`, `#outboxLossesAreRememberedAcrossRestarts`, `#theOutboxIsBounded…` |
| 4.3 | Performance monitoring | `PerfMonitor`: main-thread watchdog (stall ≥ 1.5 s WARN, ≥ 5 s ERROR), hourly heartbeat with heap/native memory and low-memory flag, `memory.high`, `memory.trim`, `memory.low`; slow-operation timing around database refreshes, decisions and automation (`Diag.timed`, inline); recoverable failures via `Diag.caught` | `#mainThreadDelaysAreClassified`, `#cancellationIsNotAnError` (timing) |
| 4.4 | Diagnostics must not slow the app | `AsyncDiagSink`: bounded queue, one low-priority writer thread; callers only build the event; overflow counted; routine lines not fsynced | `#loggingCostsTheCallerAlmostNothingAndCrashesAreWrittenAtOnce` |
| 5.1 | Intake code not pinned | Intake workflow runs only the reviewed commit and `tools/maintenance` tree (`INTAKE_TOOLS_COMMIT`/`TREE`) and installs only hash-pinned wheels (`requirements-intake.txt`); no Google client library (service-account JWT with `cryptography`) | workflow template; CI prints the tree id |
| 5.2 | Schema, authenticity, time and identity not validated | Batches `SMD2` signed by a per-phone Android Keystore key (pinned on first sight; a changed key is refused); name ↔ header ↔ content digest ↔ time checked; batch window 60 days; every line's fields, types, ranges and time validated; unknown fields dropped | `IntakeTest` (4); CI cross-check (Kotlin signs, Python verifies, forged signature refused) |
| 5.3 | Diagnostic content as instructions | Free text bounded and never rendered into the queue; sanitized notes; agent prompt treats all diagnostic content as untrusted data | `IntakeTest#test_line_schema…`, `LedgerTest#test_notes_are_sanitized…` |
| 5.4 | Retention defeated by Git history | Raw lines only in an expiring 30-day artifact outside Git; Git holds sanitized aggregates, events, device registry and a 45-day batch index | `IntakeTest#…rescreened…` (no raw lines in the tracked ledger), `#test_raw_lines_expire_and_the_index_is_bounded` |
| 5.5 | Concurrent intake and agent lose ledger updates | Event-sourced ledger: intake writes aggregates only, the agent writes one new file per event (`agent_commit` commits only its own files, rebases and retries); derived files recomputed | `LedgerTest#test_concurrent_writers…`, `GitConcurrencyTest` (real Git, two clones) |
| 5.6 | Re-downloading processed batches | Drive listing carries checksums; processed names with the same checksum are skipped without download | `IntakeTest#…never_downloaded_twice` |
| 6.1 | Abandoned INVESTIGATING | 8-hour lease; expired → NEW; three abandonments → NEEDS_OWNER | `LedgerTest#test_an_interrupted_investigation…` |
| 6.2 | Failed CI, interrupted sessions, stale branches, delayed releases, recurrence | `maint/reconcile.py` (idempotent keys): CI failure on the head, closed PR, vanished PR → fix-failed; merged → fixed with the release build that contains it, or "waiting for release"; stale branches reported; recurrence after a fix → RECURRING | `ReconcileTest` (2), `LedgerTest#…recurs_after_the_fix` |
| 6.3 | Permanent sanitized records | `ledger/history.md` (issue, first seen, state, root cause, correction, fixed build) from permanent events | `LedgerTest#…recurs_after_the_fix` |
| 6.4–6.6 | Schedule; missing data is not stability | 6 h until 15 **distinct days** with diagnostics; daily only with data in the last 26 h and on each of the two previous days, no lost diagnostics, no unresolved error in 3 days, nothing recurring; otherwise 6 h again | `LedgerTest#test_schedule_needs_positive_evidence_of_stability` |

## Integration review of `56be472` (11 December, 02:02)

| # | Issue | Fix | Regression tests / evidence |
|---|---|---|---|
| I1 | First release from `main`: v1.0.37 has schema 1, no exported schemas, no `scripts/gradle_retry.sh`; and `main`'s history is unrelated to this branch | Base build falls back to plain `gradle` and a throwaway TEST key (v1.0.37 refuses to build without a keystore); both debug APKs re-signed with that key; databases created at the BASE's own schema version (from its source; `history-sql/<n>.sql` when no schema was exported — Room validates and adopts them as for any database it did not create); rollback direction checked only when schema versions match, otherwise reported `NOT-APPLICABLE` (a downgrade, refused by `rollback_check`); non-maintenance branches and `main` use the latest PUBLISHED release as base. Commit `559edb7` records `main` as an ancestor without changing a file, so a pull request is possible | `UPGRADE_CHECK update … base v1.0.37` in CI; `upgrade_fixture.py` |
| I2 | Vault state location differed (CLI `/var/lib/…`, server `__dirname`, unit unset) | One default `/var/lib/solar-master/vault-state.json` in `vault.js` used by CLI and server; the unit sets `VAULT_STATE_FILE`; the guide uses the same; reseal hourly (a vault initialised after start-up is sealed within the hour) | `deployment.test.js` — the real server process with the unit's settings, the private configuration file, `vault init`, controller receives the vault |
| I3 | Server recovery lost the logical installation identity | `vault.js open` restores `installation-id` into the (empty) TLS directory; the server then makes a NEW key/certificate and a NEW authority journal for the SAME installation; refuses a directory of another installation. On the phone, the owner's explicit pairing may name a rebuilt host of the same installation: old keys are retired, the rotation floor restarts (`TlsAnchorPolicy`) | `deployment.test.js` (same installation id, new pin, old device credential refused, re-enrolled phone gets credentials, newer vault); `TlsAnchorPolicyTest` (2) |
| I4 | A changed `DIAG_PUBLIC_KEY` alone caused no release | Release needed when the build-inputs fingerprint (app tree, build files, `DIAG_PUBLIC_KEY`) differs from the one in the latest release notes; `publish` writes `build-inputs:` | `ReleaseInputsTest`; `WorkflowPolicyTest` |
| I5 | Older store artifacts outlived retention; the agent could edit the intake workflow | Every older `diagnostics-store` artifact is deleted after the new one is uploaded (each expires after 31 days anyway); intake and its secrets in `solar-master-intake` (agent read-only), ledger in secret-free `solar-master-ledger` written with a token limited to that repository | `WorkflowPolicyTest#test_the_intake_keeps_its_secrets_from_the_agent_and_one_expiring_store` |
| I6 | Signing configuration and first production release; debug vs release testing | `sign` reports the release environment's branch policy and reviewers; new `release-verify` job runs the SIGNED release APK on the emulator — fresh install, and as an update over the latest published release (same package, higher version code, same certificate, published checksum verified); `publish` (main only) needs it. Emulator suite and data checks run debug builds; `release-verify` checks the real file | `WorkflowPolicyTest#test_only_the_sign_job…`; CI `RELEASE_VERIFY` lines |

## Original requirements M01–M08 (as amended by the audit)

| Req | Implementation | Verified by |
|---|---|---|
| M01 | `core/Diagnostics.kt` (events, redaction, correlation, fingerprints, rate limit, async writer, two-part spool), `data/DiagnosticsRepository.kt` (crash handler, crash loop), `data/PerfMonitor.kt`, hooks across polling, Tuya, sync, commands, decisions, AI, archive, vault, updater, database refreshes, workers | `DiagnosticsTest`, `MaintenanceDeviceTest` |
| M02 | `core/DiagBatch.kt` (`SMD2`, outbox, resumable upload, retention), `data/DiagDeviceKey.kt`, own Drive folder | `DiagnosticsTest`, `MaintenanceDeviceTest`, CI cross-check |
| M03 | `tools/maintenance` (intake, triage, reconcile, agent_commit), `AGENT_PROMPT.md`, intake workflow template | `tools/maintenance/tests` |
| M04 | `maintenance-gate.yml`, `maintenance-release.yml` (+ hourly), `maintenance-rollback.yml`, `maint/release.py`, `maint/rollback_check.py`, signing isolation, upgrade/rollback check | `GateTest`, `ReleaseDecisionTest`, `RollbackSchemaTest`, `WorkflowPolicyTest`, `UPGRADE_CHECK` |
| M05 | `server/env-file.js`, `solar-master.service`, enrollment provisioning (unchanged), OpenAI server-only | `maintenance.test.js` |
| M06 | `server/vault.js` (server-authored, installation-bound), `core/VaultCopy.kt`, `data/VaultRepository.kt` | `maintenance.test.js`, `VaultCopyTest`, device test |
| M07 | `scripts/secret_scan.py` in CI over tree, history, APK and maintenance diffs; `SECURITY_AUDIT.md` | CI `SECRET_SCAN_SUMMARY` |
| M08 | All of the above; `MAINTENANCE_SETUP.md` | CI table below |

## CI evidence — run 48655320149, commit `3925375` (build, android-device, sign and release-verify green; publish correctly skipped off `main`)

| Check | Result |
|---|---|
| Credential scan | tree 0, complete history 0 (allowlist by fingerprint: synthetic fixtures, retired key), unsigned APK 0 |
| Maintenance tools (Python) | 26/26 |
| Diagnostic format cross-check | Kotlin-signed batch verified and opened by the Python intake; forged signature refused |
| JVM | 830/830 (118 suites; new `TlsAnchorPolicyTest`) |
| Server (Node) | 202/202 (new `deployment.test.js`: the documented deployment with the real server process, host loss and recovery) |
| Emulator (debug builds) | 125/125 + Room/Node 10/10; app crashes 0 |
| First-release data path (debug builds, test key) | base **v1.0.37** (history.db version 1, built from its own tag): used installation → this build: started, 0 crashes, schema 1 → current, no rows or settings lost — `UPGRADE_CHECK update result=PASSED`; rollback to v1.0.37 `NOT-APPLICABLE` (a database downgrade; `rollback_check` refuses it) |
| **Signed release APK** (`release-verify`) | `SolarMaster-1.0.317.apk` installed fresh and as an update over the published **v1.0.37** (its checksum matches its release notes): same package, version 37 → 317, the **same certificate** `109b8931…1261`; both started, 0 crashes — `RELEASE_VERIFY result=PASSED` |
| Release needed | yes: `build-inputs 526b61b6…6cab` differs from v1.0.37 (which has none) |
| Room schema history | 1..17 ok |
| Lint | Information 1, Warning 28, all in the triaged baseline |
| Unsigned tested release | SHA-256 `84f22486887aff035579b68f83e406cf14a04d417403d9506fee8ca3befa758d` |
| Signed APK | `SolarMaster-1.0.317.apk`, versionCode 317, SHA-256 `ac718b8f8387c4af3ae29e7e76bb1fc8205534e8e65b31af7642dc730e9b65b9`, 54,104,944 bytes, v2, `CN=Solar Master, O=Nisar Ahmad, C=PK`; artifact `SolarMaster-apk` id 16462543816 (until 2027-03-10) |
| Protection (reported, not changed) | `MAIN_PROTECTED false`; `RELEASE_ENVIRONMENT branch_policy={} reviewers=0` — owner step `scripts/protect-github.sh` |
| Intake pin for review | `INTAKE_TOOLS_TREE 8795f71cf7289eeeebb7a59755da169b766e5917` at commit `3925375` |

Emulator tests and the data checks use DEBUG builds (they need `run-as` to place and inspect data). The release itself is checked
by `release-verify`: the signed file, on a device, fresh and as an update over the last published release.

## Remaining limitations
- Settings this session could not change (its GitHub access may not write repository settings): branch protection, the `release`
  environment and moving the signing secrets are applied by `scripts/protect-github.sh` (owner). Until then repository-level
  secrets remain readable by any workflow on any branch.
- Drive, the service account, the private repository, the diagnostics key and the scheduled task are not set up (owner steps).
- The update/rollback check uses generated data in every table and the app's own settings, not a real household's history.
- Rollback is supported to releases built by this pipeline with the same database versions; v1.0.37 (schema 1) cannot be a rollback
  target for v2.0 (a downgrade), and older tags fail safely in CI.
- `main` and this branch had unrelated histories; commit `559edb7` records `main` as an ancestor without changing any file. The
  owner's pull request to `main` and its squash-merge are owner actions.
- Server fixes are merged like app fixes but deployed by the owner; no automatic server deployment exists.
