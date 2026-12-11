# Solar Master v2.0 — Final audit corrections (FINAL-01 … FINAL-10): completion report

Branch `chatgpt/v2-final-integration`. Verified head `f82548b`, CI run 48468020714:

| Gate | Result |
|---|---|
| JVM unit tests | 754 of 754 passed (102 suites) |
| Server tests (`npm test`) | 184 of 184 passed |
| Emulator, API 34 | 89 of 89 passed (81 main + 8 Room↔Node), same run |
| Android lint | Error 0, Fatal 0, Warning 27, Information 1 (no new warnings) |
| Release APK | `SolarMaster-1.0.278.apk`, signed with the owner's key from GitHub secrets; artifact `SolarMaster-apk` of run 48468020714 |

Status words: **Implemented** = code, tests and green CI on this branch, awaiting independent review. Nothing is marked
reviewed; green CI alone never closes an item. `NoActuator` is unchanged; every decision is simulation only.

## FINAL-01 — Unified intelligence engine
**Implemented.**
- Code: `core/IntelligenceEngine.kt` (`PlanningContext`, `requiredReserve`, `compare`, `plan`, `PlanScoring`); `service/SimController.evaluate()` builds one context per tick; `data/PlanOutcomeRepository.kt`; `data/LinkedFinanceCoordinator.kt` (`VerifiedCost`).
- Inputs: qualified night demand (low, typical, high); learned harvest only (reference potential is refused); today's remaining harvest; reserve estimate and its uncertainty; both meter budgets; pump evidence; essential load; manual intent; the B03 recovery scenario; verified marginal price.
- Removed: `loadAvgW` and the reference-potential substitute.
- Planning: three strategies are compared (grid on, battery through the night, battery to the safe reserve then grid), with feasibility, dawn reserve, grid energy, meter impact and cost.
- Priority: manual intent first, then battery protection, then the meter budget, then grid energy, then cost.
- Cost: none is used unless a projection from the authoritative pricing chain has been accepted by the server. The marginal price is the slope between its typical and high scenarios, expiring after 30 minutes. Without a verified price, planning is deterministic and invents no price.
- Output: the plan appears in the decision brief on Home and in every decision-log line (`plan=`, `planNeed=`, `planWhy=`).
- Scoring: each night's plan is scored after dawn against the measured dawn reserve and the measured night demand (trusted minutes only).
- Tests: `IntelligenceEngineTest` (8). Adverse cases covered: unqualified demand, unlearned harvest, weak harvest, Keep OFF unsafe, pump evidence, unknown battery, high-demand night, tight budget, no price, verified-cost rules, scoring.
- Limits:
  - Scoring only collects from now on; there is no replay of past nights through the new engine. The earlier `HistoricalReplay` covers the older decision engine.
  - The B03 scenario enters the plan as advice; changing utility charging needs an actuator, which stays disabled.

## FINAL-02 — Authoritative sharing
**Implemented.**
- Code: `server/intelligence.js` (controller-only, strict schema, 32 KB cap, 15-minute hold, bound to the inverter equipment epoch, idempotent repeats, withdrawn on transfer, replacement, age or clock rollback); `core/SharedIntelligenceCodec.kt`; `data/SharedIntelligenceRepository.kt`; the viewer panel on Home.
- What is shared: learned forecast and its quality, the night plan, reserve and calibration, the recovery scenario, the plan and decision with reasons, maintenance status, pump and abnormal-consumption evidence, and reports.
- Secondary phones never learn, poll or spend: learning stays gated by `ProductAnalysis.allowed()`, and the server refuses report evidence from any phone but the controller.
- Earlier commits cover scoped `SharedAlerts` keys, authority-bound alerts, untruncated urgent alerts and acknowledgement on all phones.
- Tests:
  - server `intelligence.test.js` (4);
  - `SharedIntelligenceCodecTest` (4);
  - JVM against the real server, `RealServerTest.aSecondaryPhoneReadsTheControllersLearnedIntelligenceAndTransferWithdrawsIt` (two phones, repeated delivery, transfer).
- Limit: `SharedSolarCodec` still carries the reference outlook only; learned harvest now travels in the intelligence snapshot instead.

## FINAL-03 — Comprehensive recovery package
**Implemented.**
- Code: `core/RecoveryStream.kt` (format 3) and `data/RecoveryRepository.kt`, with the passphrase, review and restore dialogs in the Data screen.
- Encryption: chunked AES-256-GCM. Each chunk is bound to its index and to whether it is the last one, so tampering, reordering, repeated chunks and truncation are all detected. The content inside is gzip NDJSON with a manifest and a counted end record.
- Contents:
  - minute telemetry with its source identities (local credential digests are removed);
  - breaker readings, the meter ledger, maintenance and the equipment book;
  - load and pump evidence, and decision history;
  - bills, held for review after restore;
  - days with their inverter tags;
  - calibration, forecast and plan-outcome history, whole-house history and portable settings.
- Never included: credentials, leases, approvals, TLS anchors, pending commands or account identities.
- Restore runs in order:
  1. Validation reads the whole file and changes nothing.
  2. A review shows the counts and any installation, inverter or version mismatch. On a linked phone, server-owned data is skipped.
  3. One Room transaction writes the rows; settings follow.
  4. A journal records progress, so an interrupted restore is reported and safe to repeat.
- Existing rows are never replaced. The report states exactly what was added and what was already present.
- Earlier work also fixed the `putDays` null-tag bug and enforces the size cap while streaming.
- Tests:
  - `RecoveryStreamTest` (6): round trip, several chunks, wrong passphrase, changed byte, truncation, reordering, repetition, overlong line;
  - device `RecoveryRestoreTest` (5): round trip, repeat, conflicts, damage, inverter mismatch, interruption. All five passed on the emulator in run 48464670621.
- Limits:
  - Large-file restore is proven at 2 000 minute rows on the device, not at a full year.
  - Evidence settings scoped to an old phone's membership are restored but are not picked up under a new phone's scope.

## FINAL-04 — HTTPS edge cases
**Implemented earlier** (see `docs/LOCAL_TRANSPORT_DESIGN.md` § Implementation and `AUDIT_TRACEABILITY.md`).
- Per-connection installation binding.
- A redirect is treated as possibly processed.
- No automatic retry of mutating requests.
- Rotation is bound to the installation and origin, rollback-protected and stored in encrypted storage; it retires the old key.
- Trust mode is explicit, with no public fallback.
- Tests: `LocalHttpsTest`, including rotation across real Android↔Node restarts.

## FINAL-05 — Billing
**Implemented.**
- Account epoch on `bill.record`, bills and exceptions; server refusals `account_changed` and `account_unbound` (old clients are refused).
- `BillAuthority` is written inside the Room transaction (`bill_authority`, Room v15).
- Exact predecessor; retired accounts kept separate.
- Pending, rejected and held bills never enter the shared projection: linked financial history comes from server-accepted bills only, and standalone history uses local bills.
- Invoice reconciliation: `BillBaseReconciliation`. Billed-month confirmation: `BillingEvidenceCodec`.
- Tests: `RealServerTest` billing cases, server FINAL-05 tests, `UpgradeTest` 14→15.
- Limit: no single end-to-end test drives first and recurring bills for both meters through account replacement on the device.

## FINAL-06 — Budget exceptions
**Implemented earlier.**
- An exception is bound to the installation, meter, account epoch and period, with server revision and expiry and a trusted clock.
- Only the latest exception counts; closed or expired ones are retired for good.
- Automatic decisions never use exceptions.
- At expiry the engine raises an alert (`METER_LOCKED`) and never requests OFF.
- Tests: `BudgetExceptionTest` and server tests.

## FINAL-07 — Optional AI and Tuya history
**Implemented, fake providers only.**
- No paid call has been made.
- Server additions:
  - read-only questions (`AiAdvisor.ask`), answered only from the controller's shared snapshot on the server;
  - each answer must cite only the fields it was given;
  - one answer per question and evidence, for every phone;
  - the same reservation, settlement, uncertain-charge handling and US$0.50 default monthly cap as reports;
  - report evidence is accepted only from the controller.
- Phone: per-installation opt-in, off by default; an automatic daily report from the controller only, through the existing qualified-evidence path, once per day; an AI card with the budget, questions and recent reports. `LocalReport` still covers AI being off.
- T03, whole-house history (`core/WholeHouseHistory.kt`, Data screen):
  - an owner-exported file or manual entry, with provenance and a fingerprint;
  - duplicates skipped; conflicts are not applied, and a correction keeps the earlier value as history;
  - coverage and unavailable days are shown;
  - values are never split between the meters;
  - included in the recovery package.
- Tests: server `ai-question.test.js` (4) plus the existing `ai.test.js`; `WholeHouseHistoryTest` (4).

## FINAL-08 — Onboarding and readiness
**Implemented.**
- `core/Readiness.kt`, `data/ReadinessRepository.kt`, and `ui/ReadinessCard.kt` on Home.
- Twelve steps: inverter, breaker, location, equipment and history review, meters, bills, reconciliation, pairing, battery learning, maintenance baseline, solar learning, operating mode.
- One next action is shown at a time, with a button to the right screen.
- Automatic learning is shown as progress, never as a task.
- A viewer is never asked for owner work.
- Each unavailable feature is explained.
- The operating mode is stated as simulation.
- The first-run screen (API key, or join by code) is unchanged.
- Tests: `ReadinessTest` (3); device `FinalReviewUiTest`.

## FINAL-09 — Screens and profiling
**Implemented on the emulator** (Pixel 6 profile, API 34, debug build).
- Screenshots:
  - `FinalReviewUiTest` captures readiness (light; dark at 320 dp and 1.3 font scale; partly set up) and the viewer panel (light; dark, large font).
  - They are printed as base64 in the job log and were inspected.
  - Two defects were fixed from that review: a raw minute number in the abnormal-consumption line, and an ISO date.
  - Semantics: state descriptions are asserted. Reduced motion is on in every capture.
- Profile, run 48466638920:

| Measure | Result |
|---|---|
| Cold start | 1.70 s, 1.74 s and 1.96 s |
| Memory | PSS 76.7 MB, RSS 168 MB, Java heap 12.3 MB, native heap 14.6 MB |
| CPU at idle | 0 % |
| Database | `history.db` 188 KB with a 512 KB write-ahead log |
| Large import | 60 000 rows in 19.6 s; a periodic task's longest pause was 130 ms (asserted under 1.5 s) |

- Run 48468020714 at `f82548b` gave the same picture: cold starts of 1.97, 1.94 and 2.03 s; demo Home start 2.78 s; PSS 79.0 MB.
- Frame timing is **not yet measured**. On the first-run screen it recorded 1 frame. On the demo Home, the scripted swipes recorded 0 frames, which suggests the swipe did not reach a scrollable view. This stays open.
- Limits: no frame timing; no real TalkBack session (semantics only); no physical-phone profile.

## FINAL-10 — Re-evaluation, commissioning readiness, delivery
- Requirement status: this report and `docs/AUDIT_TRACEABILITY.md` (GAP, AUD and CP1 rows) are the current list. The FINAL rows are above.
- Tariff boundary: unchanged and conservative. There is no notified IESCO schedule for 2027; after 31 December 2026 the price is unavailable rather than guessed.
- Software commissioning checklist:
  - ✅ Commissioning state `SIMULATION`; `NoActuator` is the only actuator.
  - ✅ Interlocks, open-cause tracking and authority fences are tested.
  - ✅ No command is ever restored from backup.
  - ✅ Readiness shows the operating mode on Home.
  - ⛔ Physical facts are unverified (GAP-22): breaker duty, fault bits, restore behaviour, pump restart, battery limits.
  - ⛔ Owner approval for real switching.
- APK installation: download the `SolarMaster-apk` artifact, allow installation from this source, and install. It is signed with the owner's key, so it upgrades the existing app in place and keeps all data. Room migrations run 1→15 automatically (device-tested from released v1).
- Recovery: Data → Make a recovery file (passphrase of at least 10 characters). On a new phone: Data → Restore, choose the file, enter the passphrase, review the summary, then Restore. Keys and pairing are entered again; a linked phone pairs afresh to get authority.

## Genuine blockers (outside software)
1. Physical verification (GAP-22) and separately approved commissioning before any real switching.
2. The 2027 IESCO tariff is not yet notified.
3. The owner must turn on AI on the server, and approve paid AI use, before any provider call.
4. A physical-phone profile and a TalkBack session need the owner's phone.

## Unfinished software (next)
- Frame-timing measurement on a scrolling screen.
- Replay of history through the new planning engine.
- A device test of a full-year restore.
- A device end-to-end test of first and recurring bills for both meters.
- The next phase, LAI-01 … LAI-14 (received 10 December 2026), starts from this head.


## Follow-up: review items R1 … R8 (10 December 2026)

All eight items are complete. Evidence comes from run 48476511642 at `c15f79f` (that head also carries LAI packages 1–7). Results: JVM tests 789 of 789; emulator 104 of 104 (95 main and 9 Room↔Node); lint Error 0 / Warning 27 (unchanged); server tests 188 of 188.

| Item | Result on the device or in CI |
|---|---|
| R1 Replay through the planner | `PlanReplayTest` proves no future data leaks into a night's plan; the replay card shows the result. |
| R2 Frame timing | Measured in-process with FrameMetrics while production screens scroll on the CI emulator (software GPU, debug build): Energy meters p50 52 ms / p90 84 ms; Data p50 51 / p90 84; Maintenance p50 67 / p90 100; Settings p50 50 / p90 84. The demo Home does not scroll, so it draws no frames. These numbers reflect the emulator's software rendering. A release build on the owner's phone is still to be measured (GATE). The adb `gfxinfo` route records 0 frames even with the app focused; the in-process figures are the evidence. |
| R3 Full-year recovery | `FullYearRecoveryTest`: 525 600 rows, encrypted file 4.24 MB. Export 17.6 s, validation 11.0 s, restore 18.4 s, repeat 26.6 s (nothing added). Peak heap 35 MB of 192 MB. An interrupted restore changed nothing; the result was row-for-row identical. |
| R4 Bills, both meters, account replacement | Passed against the real server and Room. |
| R5 The strategy steers decisions | `DecisionPipelineTest`: the plan moves the evening onto the battery in simulation; interlocks still overrule it; manual intent wins. |
| R6 Honest outcome learning | Episodes are SIMULATED and bound to installation, inverter and authority; only the deciding phone writes them. |
| R7 Portable knowledge | Restore re-keys installation knowledge to the replacement phone; no authority is restored (device test). |
| R8 Traceability | `docs/TRACEABILITY.md` is the single current list. |
