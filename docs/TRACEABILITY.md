# Solar Master v2.0 — requirements traceability (single current list)

Reconciled on 10 December 2026 at branch `chatgpt/v2-final-integration`.
This file supersedes `REQUIREMENTS_TRACKER.md` and `REQUIREMENTS_AUDIT.md` as the status list. Those files are kept as history; their "open" and "CI pending" notes describe earlier commits. Where this file and the code disagree, the code and its CI run win.

## How to read the status

| Status | Meaning |
|---|---|
| **IMPLEMENTED** | Production code, tests and green CI on this branch. Not yet independently reviewed. |
| **PARTIAL** | Software exists. The named remainder is software work still to do. |
| **GATE** | Needs physical verification, owner action or separate approval. Software is not the blocker. |

Every row names its entry point and its tests, and cross-references later findings (GAP, AUD, CP1, FINAL, and items R1–R8 from the 10 December review).

## Revision 4 requirements (F01 … R01)

| ID | Requirement (short) | Status | Entry point · tests · notes |
|---|---|---|---|
| F01 | Strict timestamps, freshness, nullable values, exclusion of bad samples | IMPLEMENTED | `data/SolarApi` parsing; missing values are never zero (GAP-11). `ProviderDataQualityTest`. |
| F02 | Central command authority, durable operation ids, no unsafe retry, accepted vs confirmed, recovery | IMPLEMENTED (simulation) | `CommandRunner`, `OperationSession`, Room `inverter_operation`, server `command.*` (GAP-14, CP1-01/02). `CommandRunnerTest`, `RealServerTest` recovery cases. Real writes are GATE (A05). |
| F03 | Tuner report-only; no unattended writer; numeric bounds | IMPLEMENTED | Tuner screen report-only; legacy writers blocked; `NoActuator`. |
| F04 | Conservative shared API budget, persisted cooldown, no reset on key change | IMPLEMENTED | `ProviderBudget` (monotonic window), server `provider.cooldown` shared (GAP-12, CP1-06). |
| F05 | Encrypted secrets fail closed, backup allow-list, no credential leak, authenticated transport | IMPLEMENTED | `Store.secure*`, `RecoveryRepository` (no credentials, leases, TLS anchors or commands; FINAL-03), local HTTPS with pinning (GAP-03, FINAL-04). `LocalHttpsTest`, `RecoveryStreamTest`, `RecoveryRestoreTest`. |
| D01 | Non-destructive Room migrations; durable history; indexed; backup and restore | IMPLEMENTED | Room v15, migrations 1→15 device-tested from released v1 (`UpgradeTest`, `MigrationFailureTest`). Full-year encrypted backup and restore: `FullYearRecoveryTest` (R3). Decision retention is 180 days; LAI-07 replaces this with the permanent retention policy. |
| D02 | Bounded ZIP/text import with coverage, bad rows and de-duplication; gap-aware replay | IMPLEMENTED | `TelemetryImport`, `ImportPlan` (same file → same source, CP1-05), `HistoricalAutomationReplay`; replay through the unified planner is `PlanReplay` (R1). Running the owner's private November file is an owner action (GATE). |
| D03 | Distinguish isolation, outage, rejection, breaker state and unknown; no inferred outages | IMPLEMENTED | `OpenCauseClassifier`, `BreakerRecord`, alert engine (CP1-03). Telling a true upstream outage from deliberate isolation on real equipment is GATE (GAP-22). |
| T01 | Tuya 3.4 LAN configuration, DPS decoding, per-field age | PARTIAL / GATE | `TuyaDecode`, `TuyaMonitor`, owner-initiated discovery (GAP-17). DPS semantics on the owner's breaker (fault bits, prepaid) are GATE (GAP-22). |
| T02 | Tuya monitored independently of the inverter API; safe reconnect | IMPLEMENTED | An independent polling loop; the decision holds on stale breaker data. Behaviour with no internet on the real device is GATE. |
| T03 | Optional historical daily or monthly import; absent vs zero; de-duplication; no paid plan | IMPLEMENTED | `WholeHouseHistory`, `WholeHouseHistoryRepository`, Data screen (FINAL-07): owner-exported file or manual entry; nothing is fetched from Tuya. `WholeHouseHistoryTest`. |
| M01 | Transactional dual-meter ledger; boundaries; unknown allocation kept; 170/200 kWh | IMPLEMENTED | `MeterLedger`, `MeterRepository`, `meter_journal`; uncertain increments are reserved conservatively. `RoomSyncIntegrationTest` (selections, conflicts). |
| M02 | Guided manual meter change; billing vs calendar windows; corrections | IMPLEMENTED | Meters screen prepare, confirm and reconcile; `MeterAccounting` windows. Physical readings are entered by the owner. |
| M03 | Bill import and scan, confirmation, classes, taxes, actual vs estimate | IMPLEMENTED | `BillRepository` (v15 authority row), OCR review, `BillBaseReconciliation`, account epochs (FINAL-05). Device: `firstAndRecurringBillsForBothMetersSurviveAnAccountReplacement` (R4), `BillScannerDeviceTest`. |
| M04 | Predict remaining allowance and cost; recommend a change before the limit | IMPLEMENTED | `MeterBillForecast`, `AuthoritativeBillPricing`, `VerifiedCost` (FINAL-01). The 2027 tariff is not notified (GAP-08, GATE). |
| A01 | Two-minute evaluation, hysteresis, dwell, adaptive reserve, heavy-load protection | IMPLEMENTED (simulation) | `SimController` → `DecisionPipeline` → `EnergyDecisionEngine` → `CommandInterlocks`. The reserve and the evening strategy come from `IntelligenceEngine` (FINAL-01, R5). `DecisionPipelineTest`, `IntelligenceEngineTest`. |
| A02 | Manual holds, generations, fault, prepaid and restore safeguards; no blind replay | IMPLEMENTED | Shared intent with generation fencing; `DecisionAuthority`; restored packages never carry commands (FINAL-03). |
| A03 | Pump and external load inference; uncertain means hold | IMPLEMENTED | `PumpProtection` (CLEAR needs a learned signature and a matching reading). Real pump signatures are GATE (owner training). |
| A04 | Replay recorded scenarios; no fabricated savings | IMPLEMENTED | `HistoricalAutomationReplay`; `PlanReplay` checks plans with no future data and reports nights that would have gone below the protected level (R1). `PlanReplayTest`. |
| A05 | Supervised switching commissioning, electrician review, explicit enable | GATE | `NoActuator`; commissioning state `SIMULATION`. Checklist: `FINAL_AUDIT_REPORT.md` § FINAL-10. |
| B01 | Current-based battery estimator, uncertainty, usable vs nominal | IMPLEMENTED (advisory) | `BatteryIntelligence`, `ReserveEstimate` with a lower bound; reported SOC is not ground truth. Measured capacity is GATE / LAI-06. |
| B02 | Backup time, deep discharge, insufficient charge, capacity trend, manufacturer limits | PARTIAL | Battery-care review, cycle analysis, full-to-full recovery. Manufacturer limits and measured capacity are GATE. Lifelong battery history is LAI-06. |
| B03 (owner) | Adaptive AC-return charging recovery | IMPLEMENTED (advice only) | `AdaptiveChargeRecovery`, `ChargeRecoveryRepository`; feeds the planner as `RecoveryAdvice`. Changing the charging current is GATE (actuation). |
| W01 | Fixed-site weather, cached, graceful failure | IMPLEMENTED | `WeatherRepository` with consent-confirmed site. |
| W02 | Five-day harvest forecast with range; learning from about 15 days; measured error | IMPLEMENTED | `SolarForecast` calibration (`MIN_LEARN_DAYS` 15), prospective accuracy ledger; the learned harvest is shared (FINAL-02). |
| W03 | Hourly forecast, sunset reserve, demand and meter budget | IMPLEMENTED | Sunset readiness, grid forecast audit, night plan. |
| H01 | Maintenance due dates, no invented completion, persistent reminders | IMPLEMENTED | `MaintenanceRepository`; readiness asks for a baseline (FINAL-08). |
| H02 | Adaptive electrolyte inspection; never infer the water level | IMPLEMENTED | Charge- and heat-driven intervals; no water-level claim. |
| H03 | Filters, panel cleaning, terminals, cooling, warranty history | IMPLEMENTED | Equipment book (GAP-18), maintenance outcome analysis (observational). |
| H04 | Unusual consumption, pump runtime, cooling, alerts, weekly and monthly summaries | IMPLEMENTED | Periodic health reports, `LocalReport`; abnormal night demand from plan outcomes is shared (FINAL-02). |
| S01 | Multi-phone enrolment, one writer, transfer, partition safety, synchronised data | IMPLEMENTED | Authority journal, shared log, transfer, shared intelligence. `RealServerTest` (two phones), `RoomSyncIntegrationTest`. A test with two real phones is GATE. |
| S02 | Watchdog, heartbeat, offline status, restart recovery, lifecycle | IMPLEMENTED | Foreground service, heartbeat, `AuthorityGateTest`; a 60 000-row import does not starve a periodic task (`FinalReviewUiTest`). |
| I01 | Optional read-only AI, questions, period analyses, cache and de-duplication | IMPLEMENTED (fake providers) | `ai-advisor.js` reports and questions; phone `AiRepository`, `AiCard`. `ai.test.js`, `ai-question.test.js`. Paid use is GATE (owner). |
| I02 | Secure backend key, opt-in, strict monthly spending, no tools or control | IMPLEMENTED | `ai-budget.js` (US$0.50 default cap, reservations, uncertain charges); opt-in is off by default. |
| U01 | Three tabs, themes, readable dashboard, controls, meter budgets | IMPLEMENTED | Home, Energy and Activity tabs, with a separate Settings screen. |
| U02 | Integrated forecast, maintenance and AI; explicit states; accessibility; performance | IMPLEMENTED | Readiness card, shared panel, AI card; demo, offline and error states. In-process frame timing: `FrameTimingTest` (R2). |
| U03 | Emulator screenshot review, small screens, font scale, reduced motion | IMPLEMENTED (emulator) | `FinalReviewUiTest` captures, inspected. A real phone and TalkBack are GATE. |
| R01 | CI tests, traceability, no live devices or secrets, signed release only after approval | IMPLEMENTED | CI gates JVM, server, emulator and lint. This file. A release needs owner approval (GATE). |

## Later finding sets

| Set | Where | Status |
|---|---|---|
| GAP-01 … GAP-22, AUD-01 … AUD-12 | `AUDIT_TRACEABILITY.md` (rows updated there) | All IMPLEMENTED or CI VERIFIED except GAP-22 (GATE) and GAP-08 (tariff data GATE) |
| CP1-01 … CP1-08 | `AUDIT_TRACEABILITY.md` | IMPLEMENTED |
| FINAL-01 … FINAL-10 | `FINAL_AUDIT_REPORT.md` | IMPLEMENTED |
| R1 … R8 (review of 10 Dec) | below | IMPLEMENTED; CI evidence in `FINAL_AUDIT_REPORT.md` § Follow-up |
| LAI-01 … LAI-14 | `LAI_TRACEABILITY.md` | Mostly CI VERIFIED; PARTIAL, GATE and NOT DONE items listed there |

## Review items of 10 December (R1 … R8)

| Item | Code | Tests |
|---|---|---|
| R1 Replay through the unified planner, no future leakage | `core/PlanReplay.kt`, `PlanReplayRepository`, Automation replay card | `PlanReplayTest` |
| R2 Frame timing on scrollable production screens | `FrameTimingTest` (FrameMetrics on Home, Energy and Activity), adb profile with wake and unlock | device run |
| R3 Full-year encrypted recovery on the emulator | `FullYearRecoveryTest` (525 600 rows: interruption, repeat, integrity, time, memory) | device run |
| R4 Bills for both meters with account replacement | `RoomSyncIntegrationTest#firstAndRecurringBillsForBothMetersSurviveAnAccountReplacement` | device + Node |
| R5 The strategy steers simulated decisions; interlocks independent | `Snapshot.plannedStrategy`, `DecisionPipeline`, `EnergyDecisionEngine` | `DecisionPipelineTest` |
| R6 Honest outcome learning | `core/PlanOutcome.kt`, `PlanOutcomeRepository` (SIMULATED, bound, controller-only) | `PlanOutcomeTest` |
| R7 Portable knowledge on a replacement phone | `installationScope()`, `PortableKnowledge`, restore re-keying | `RecoveryRestoreTest#portableKnowledge…` |
| R8 Traceability reconciliation | this file | — |
