# Solar Master v2.0: external audit package

Prepared 11 December 2026 for an independent reviewer. The author of the code is Claude (with earlier work by ChatGPT). This package is not an audit. It tells a reviewer what to look at and what the project claims.

## What is under review

- Repository `nisar87/Inverter_Management` (public). Baseline: `main` at the latest release tag (v1.0.391 at the time of writing).
- Specification: "Solar Master v2.0 Master Development Specification, Revision 4" (owner document, held by the owner).
- Current status list: `docs/TRACEABILITY.md`. Earlier audits: `docs/INDEPENDENT_ARCHITECTURE_AUDIT.md`, `docs/FINAL_AUDIT_REPORT.md`, `docs/SECURITY_AUDIT.md`.

## What the project claims

1. The app reads an inverter (Inverex Yukon 3.2 kW, 24 V) through the Smart Solar API and a Tuya breaker on the local network. It keeps history, a dual-meter budget ledger, forecasts and battery estimates.
2. It decides, every two minutes, when the grid should be on or off. **This runs as a simulation. The automatic decision cannot act, and no code path switches the breaker** (`NoActuator`; commissioning state `SIMULATION`). **The app can write inverter settings by hand**: Settings, Inverter controls (passcode-protected, `ControlScreen.kt`, `Api.setSetting`), kept on purpose because specification section 9.1 asks to preserve the manual controls. This includes output priority (grid or battery) and battery voltage limits. The only automatic write to the breaker is the sensor refresh signal (DPS 106 = true, about once a minute); the owner can turn it off in Settings. Owner decision: manual inverter control stays in the release; it is not part of the simulation.
3. AI features are optional, read-only and off by default. AI never issues commands. There are two separate AI budgets: (a) the normal advisor, default cap US$0.50 per month (`ai-budget.js`); (b) the owner-authorised "intensive learning" period, which uses the Claude API for a window of about 25 days with an allowance of at most US$100, started only by the owner in the server dashboard (`docs/INTENSIVE_LEARNING_SETUP.md`, `INTENSIVE_LEARNING_AUDIT.md`). Intensive learning needs the server, a server-only API key, eligible provider credit and the owner's explicit authorisation. It is not enabled and has never made a live call.
4. Secrets are not stored in the repository or in the APK.
5. Release APKs are built by CI and signed in a protected environment. The signing certificate SHA-256 is `109b8931480ae4f957462ffb9ad4fb77f2b947415c4d1d2d2b3f3d0540471261`.

## What a reviewer should try to break

| Area | Question | Start here |
|---|---|---|
| Actuation | Is there any way to send a breaker write from the app or server? (Manual inverter writes exist by design: `ControlScreen`, `Api.setSetting`.) | `NoActuator`, `CommandRunner`, `CommandInterlocks`, server `command.*` |
| Decision policy | Can stale, missing or contradictory data produce a switch request? | `EnergyDecisionEngine`, `DecisionPipeline`, `SimController` |
| PV voltage | Is the 500 V open-circuit limit and the 120 V MPPT floor used correctly? Is the cold-morning Voc estimate sound? | `Dashboard.kt` (SolarStringCard), `PvStringEstimate.kt`, `EnergyDecisionEngine.kt` (`pvMinV`) |
| Secrets | Can a key, local key or token reach logs, backups, diagnostics or the repository? | `Store.secure*`, `RecoveryRepository`, `scripts/secret_scan.py`, `Diag` |
| Backup and recovery | Can the recovery key be lost or exposed? Does re-keying lose data? | `ArchiveRepository.setUp`, `newRecoveryKey` |
| Meter ledger | Can usage be double counted, reset on meter change, or lost across a gap? | `MeterLedger`, `MeterRepository`, `MeterAccounting` |
| Tuya | Are DPS 16, DPS 1 and the refresh trigger handled as the spec says? Are protection and prepayment settings never written? | `TuyaDecode`, `TuyaProtocol`, `TuyaMonitor` |
| Server | Authentication, rate limits, single-writer rule, TLS, vault handling | `server/` and its tests |
| AI | Spending cap, opt-in, no tool use, no credential leakage | `ai-advisor.js`, `ai-budget.js` |
| Release | Can an unsigned or wrongly signed APK be published? | `.github/workflows/build.yml`, branch protection, `release` environment |

## How to run the checks

- Android unit tests, lint and release build: CI job `build`.
- Emulator tests: CI job `android-device` (about 50 minutes).
- Node tests: `cd server && node --test`.
- Secret scan: `python3 scripts/secret_scan.py tree`.
- Every release's signing log shows the certificate fingerprint.

## Known limits (stated by the project, to be checked, not assumed)

- Nothing was tested on the owner's real inverter or breaker by the author.
- Real switching, pump restart behaviour, Tuya fault bits and power-return behaviour are gated on an electrician review and supervised commissioning (`A05`, GAP-22).
- The 2027 tariff is not published (GAP-08).
- The solar forecast uses the owner-set "Solar panels (good weather)" output (default 3,200 W), then learns a correction from about 15 days of measured harvest. The owner's array is about 10 panels of 525 W nameplate in one series string and gives about 3 kW on a good day, so the default is close. The forecast has not yet been checked against real harvest.
- The array nameplate (5,250 W) exceeds the datasheet's 4,000 W maximum PV power, and the open-circuit voltage (Voc) of ten panels in one string in cold weather may pass the 500 V limit. The working voltage the inverter shows does not reveal this. The app now estimates cold-morning Voc from the owner's panel count, panel Voc and coldest temperature (Settings, Inverter) and warns, but it is an estimate: an installer must confirm Voc at the lowest site temperature before winter. The app does not act on it.
- Equipment keys (Tuya local key, Smart Solar key) are handed to the controller phone by the server and cannot be withdrawn from a lost phone by software. The procedure is in `docs/KEY_ROTATION.md`.
- Meter ledger: a single lower or out-of-order counter reading marks the affected window incomplete and the budget stays locked until the owner reconciles. This is conservative on purpose; it is not tested against every glitch.
- The in-app updater's APK signature check (`Updater.kt`, `UpdateLogic.kt`) has not been reviewed by an independent person.
- The diagnostic log reader and the free server install are not verified end to end.
- The visual design has been checked on emulator screenshots only, not on a real phone.

## What the owner asks the auditor to deliver

A written report with findings ranked by severity, the evidence for each, and a list of anything the project claims that the reviewer could not confirm.

## Candidate 5 notes (after the audit of 6b25c8f)
- Candidate 4 (6b25c8f) had lost the 5-second changes because of a stale local branch. Candidate 5 restores them: default check every 5 s, at most 20 provider requests a minute per phone, strict server poller, safe reserve clamp.
- A phone that is NOT paired with the server checks at most every 30 s (so two unpaired phones with one key cannot pass the provider's 30 a minute).
- S-1: the refresh-signal switch text now says the meter budget stops when it is off.
- S-3: when the estimated next reading date passes, the days around it count as uncertain (reserved), not zero.
- S-4: one overall login limit (30 wrong tries an hour for all outside addresses); the home network can still sign in. Proxy mode still shares one address counter.
- pvMinV now reaches the main plan, the interlock, the plan replays and the outcome checks.

## Candidate 6 notes (second re-audit of 6b25c8f)
- NEW-02: OkHttp no longer retries a connection failure on its own, so one counted call is one HTTP attempt.
- NEW-01 (partly): request stamps and the progress mark are saved in one synchronous write before each call. Not done: a boot identity; after a reboot the old mark stays conservative.
- NEW-05: the server poller uses the monotonic clock by default.
- NEW-07: the billing cycle can move forward for up to 100 years of months. A13: the unknown-bank return can no longer be below the owner's reserve. A32: archive restore stops if the key cannot be saved.
- Open and not changed: NEW-03 (reserve budget for a whole manual command), NEW-04 (split display fetch from other work), NEW-06, A35 (max_charging_current ceiling, no manufacturer limit guessed), A36, A06 widget, A05/A12 residuals. These are for the owner's decision.
