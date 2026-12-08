# Solar Master v2.0 — implementation status

Spec: Solar Master v2.0 Master Development Specification, revision 4 (8 Dec 2026). Baseline: v1.0.37 (branch `dev`).
Rule used here: an item is "done" only when it is implemented, covered by a test that ran in CI, and (for UI) built. Nothing below was run against live equipment.

## Milestone 1.1.x Foundation

| Item (spec section) | State | Evidence |
|---|---|---|
| Fault dates compared as text against ISO dates (4) | Fixed | `FaultDate` in `core/DayStats.kt`; used in `Advisor.kt`, `TunerRun.kt`, `FaultLog.merge`. Tests: `FoundationTest` (3 cases). |
| Tuner charging-current guard used OR (4) | Fixed | `Tuner.withinProfile` now needs the 20 % ceiling AND the inverter limit; negative or non-finite numbers are rejected. Test: `chargingCurrentMustRespectBothLimits`. |
| API key replacement cleared the vendor cooldown (4) | Fixed | `SettingsScreen.kt` no longer resets `paused_until`. No automated test (UI code); reviewed by reading. |
| Telemetry export import, zip and plain tab text (5) | Core done, not yet in the UI | `core/TelemetryImport.kt`: header check, strict dates (dd-MM-yyyy, Asia/Karachi), blank = null, duplicates, gaps, bad rows, bounded zip reading with no path extraction. Tests: `TelemetryImportTest` (7). |
| Current-based charge counter, reported percentage never counted as charge (9) | Core done | `ChargeCounter` in `TelemetryImport.kt`. Test reproduces the 29 Nov 17:00/17:01 fixture. |
| Command journal and single write door (4) | Done for inverter settings | `core/Commands.kt`: all four write paths (Control, Automation, Tuner, Tuner undo) go through it; journalled before sending; automatic sources refused on missing/old data; pending entries become "unconfirmed" after a restart; no retries. Tests: `CommandsTest` (4). Not done: persisted request-per-minute reservations, per-intent generation counters (belong to the breaker path). |
| Staleness guard on every write | Done for inverter settings | `Commands.gate`; manual writes are not blocked by it by design. |
| Room migrations for the new tables (5) | Not started | |
| Server hardening (12) | Not started | |
| Regression for strictly parsed vendor timestamps (4) | Not started | |

## Milestones 1.2.x and 1.3.x: pure cores only
| Item | State | Evidence |
|---|---|---|
| Tuya decoder, DPS map, freshness classes, observation-mode write allowlist (6) | Core done | `core/TuyaDecode.kt`, `TuyaDecodeTest` (8) with the three observed payloads. No network transport exists: no LAN code, no library chosen, nothing talks to the breaker. |
| Dual-meter ledger (7) | Core done | `core/MeterLedger.kt`, `MeterLedgerTest` (7): integer hundredths, planning and billing windows, unassigned steps, 130 kWh case, reset handling. Not stored, not on screen, not fed by real counter readings. |
| Decision engine, Auto / Keep ON / Keep OFF, reason codes (8.2) | Core done | `core/EnergyDecisionEngine.kt`, `EnergyDecisionEngineTest` (16). Nothing calls it; no scheduler, no persistence of intent, no UI, no simulation runner. |
| Tuya transport, breaker commands, commissioning, host mode | Not started and gated | Needs a verified library, the owner's electrician review and supervised tests (spec 8.3). |

## Later milestones
1.4.x weather and forecasting, battery estimator beyond the charge counter, 1.5.x premium experience (three tabs, light theme, screenshots, notifications, accessibility checks): **not started**.

## UI state (v1.0.37 baseline)
New theme, Inter font, vector icons, gear in each area, Home sentence and tiles. Not matching the spec: it requires three tabs (Home, Energy, Activity) plus Settings, Auto / Keep ON / Keep OFF on Home, light theme, and screenshots. The current app has five tabs. Re-planning needed; see decisions.

## November data (private; numbers only, no rows kept in the repo)
43,139 rows in 30 files, tab-delimited text. 0 duplicate minutes, 61 missing minutes, 12 gaps, longest 49 min (7 Nov 16:23). 0 unreadable rows.
Mode `B` (battery) for 15,535 minutes, 36 % of the month; AC below 50 V for 15,528 minutes in 91 episodes. Fault code `a5` appears 15,522 times and only alongside mode `B`, so it reads as "AC absent", not a fault; this is a reading, not confirmed. Real faults: code 04 six minutes, code 07 one minute.
Average load 505 W; mean 22:00–05:59 load 410 W (the owner's 700–1,000 W estimate is not what this month shows). Peak load 3,515 W, peak solar 3,314 W. Lowest battery 21.1 V.
Fixture check: 29 Nov 17:00 and 17:01 match the spec exactly (AC 0 V, 21.1 V, 139 A, reported 0 %, then 232.4 V, 24.7 V, reported 42 %).
There is no way to tell scheduled isolation from real load shedding in this month; the spec says to keep them apart.

## Decisions
- Work stays on `dev`; no release until the owner has tested on the phone.
- No credentials, device IDs or raw telemetry are committed.
- Tuner stays report-only (spec 4, 9.1).

## Next
1. Write-path audit and `CommandCoordinator` with a journal (spec 4).
2. Wire the import into Settings and show the coverage report.
3. Room tables for samples, grid events and the command journal.
4. Tuya adapter interfaces and decoder with the observed DPS fixtures.
