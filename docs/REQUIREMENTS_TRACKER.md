# Solar Master v2.0 — implementation and acceptance tracker

This is the development checkpoint supplement to Revision 4 (8 December 2026), not a replacement for its detailed requirements. Preserve the existing app and its data. The code and CI at each pinned commit are evidence; a planned feature is not a completed feature. No private bills, device identifiers, local keys, API secrets, precise installation location or raw household telemetry belong in this public repository.

## Operating constraints

- One authoritative controller for all enrolled phones; secondary phones are clients, not independent controllers. Explicit controller transfer with safe reconciliation, no automatic takeover during a network partition. Shared rate budget, meter ledger, maintenance records, intent, commands and AI reports.
- Local-first operation; no fixed Tuya switching schedules, mandatory subscriptions, paid AI or new hardware. Optional cloud history and AI never control hardware. No release or live actuation without owner and electrical commissioning gates.
- 170 kWh operational allowance per physical meter; 200 kWh desired billed ceiling, not a guarantee. Manual changeover only; calendar planning renews on the 1st, actual billing periods tracked separately. Tuya cumulative counter includes pump and all downstream grid consumption; never add pump estimate to it.
- Auto / Keep ON / Keep OFF; indefinite manual intent, explicit resume Auto. Fault/trip, unknown unsafe state, unavailable data and physical protections take priority. No automatic reclosing after trips. Avoid cutting power to running pump or unknown external heavy loads. Explicit budget exception and auditable approval if needed.
- Premium Android experience: Home, Energy, Activity, separate Settings; clear live/demo/unknown/offline states, elegant light/dark, unclipped values, responsive animated energy flow, accessible controls, reduce motion, notifications only when useful.
- Temperature displayed in Celsius. Fixed installation location obtained with user consent, not continuous phone tracking. Store no personal fixture data publicly.
- AI advisory optional, initial $0.50/month application budget, secure backend key, no secrets in APK. Core operation independent of OpenAI. Human-readable evidence, uncertainty, and no direct commands or unverified battery settings.

## Workstreams and acceptance gates

| ID | Requirement and acceptance evidence | State at baseline |
|---|---|---|
| F01 | Strict vendor timestamps; dynamic freshness, nullable measurements and source quality; malformed/future/duplicate samples excluded from decisions | Partial |
| F02 | Central command authority, durable operation IDs, valid options, serialization, no unsafe retries, accepted vs confirmed, recovery; manual actions verified | Partial |
| F03 | Tuner report-only; no legacy unattended writer before commissioning; numerical bounds reject invalid/negative/nonfinite values | Review branch source changes; tests added, CI pending |
| F04 | Device-wide conservative API budget 8/min, persisted reservations/cooldown, shared across clients, no reset on key change | Partial, per-phone only |
| F05 | Encrypted secrets fail closed, safe backup allowlist, no credential leak, authenticated transport | Partial |
| D01 | Non-destructive per-device Room migration; durable raw telemetry, quality, decisions, commands, grid events, meter transitions, maintenance and forecasts; indexed history and backup/restore | Partial, v2 schema only |
| D02 | Import bounded ZIP/tab text, report coverage, bad rows, deduplication; private November replay and gap-aware analysis | Integrated importer; real-device import pending |
| D03 | Distinguish intended isolation, upstream outage, inverter rejection, breaker state and unknown. No inferred actual outages from missing data | Partial |
| T01 | Tuya 3.4 LAN discovery/secure configuration, observed DPS 106 refresh only in observation; DPS 16 position, DPS 1 counter /100, raw fault, prepayment, current/power/PF/frequency/leakage; per-field age and coherence | Simulated only |
| T02 | Independently monitor Tuya even when inverter API fails; safe reconnection, verified no-internet behavior, report counters and gaps | Partial |
| T03 | Optional historical daily/monthly cloud import; distinguish absent data from real zero, no paid plan required, no dependency on trial; deduplicate/reconcile with local counter and bills | Not started; account-level API access inconclusive |
| M01 | Durable transactional dual-meter ledger, exact boundary readings, unknown allocation retained, reset/rollover handling, 170 allowance per meter and 200 margin; no deletion/truncation of active-period history | Partial, old UI/accounting and capped log still conflict |
| M02 | Guided manual meter change and current physical meter readings; past usage preserved on return, billing-window vs calendar-window tracking and corrections | Partial |
| M03 | Import/scan bill and physical meter, confirm extracted values, protected/unprotected status, historic monthly units, taxes/subsidies/FPA, actual bill vs estimate, separate cost reconciliation | Not started |
| M04 | Predict remaining allowance and grid cost from usage and weather; recommend change before limit, no abrupt interruption of heavy loads | Not started |
| A01 | Two-minute policy evaluation, solar hysteresis, sustained conditions, dwell and transitions, adaptive reserve, conservative heavy-load protection | Integrated simulation only |
| A02 | Persist manual holds/desired vs actual state; command generations; stale/fault/prepaid/power restoration safeguards, fresh confirmation, no blind replay | Partial |
| A03 | Pump and external load inference using synchronized comparable measurements; uncertain means hold; pump runtime, energy/cost and abnormal long runs | Not started |
| A04 | Replay historical/recorded scenarios, report simulated decisions and limitations; no fabricated counterfactual savings | Partial |
| A05 | Supervised breaker switching commissioning, verified device ratings, electrician review, pump restart and protection behavior, explicit local enable; no live actuation before pass | Blocked on hardware gates |
| B01 | Current-based battery estimator, voltage sag, calibrated charge and discharge, missing intervals/uncertainty, nominal vs usable reserve; reported SOC is not ground truth | Partial |
| B02 | Backup time at comparable loads, low reserve, repeated deep discharge, insufficient charge, deteriorating capacity, charging efficiency and health observations; verified manufacturer limits before recommendations | Not started/partial |
| W01 | Fixed site weather including radiation, clouds, temperature °C, rainfall, wind, sunrise/sunset, sunshine; cached, graceful failure | Not started |
| W02 | Tomorrow and next five days expected harvested kWh with range and confidence; potential vs curtailed generation; historic weather/telemetry matching, ~15 valid days initial learning target, measured forecast error, seasonal adaptation | Not started |
| W03 | Hourly forecast, sunset reserve, predicted grid demand/meter budget, recommendation of productive appliance periods; weather advisory, fresh local data for commands | Not started |
| H01 | Maintenance tasks: initially due on owner-selected date (tomorrow), no invented prior completion; independent actual completion logs and due dates; reminders persist until confirmed | Not started |
| H02 | Adaptive flooded battery electrolyte inspection using charge amp-hours, charging exposure, ambient/verified sensor temperatures, prior inspections/top-up; never infer actual water level, cap intervals to manufacturer guidance | Not started |
| H03 | Inverter filters/vents, panel cleaning (weather-adjusted performance and dust; exclude shading/curtailment), battery terminals, cooling anomalies, equipment inspection, warranty/repair/replacement history; safe maintenance instructions | Not started |
| H04 | Learn normal loads and temperatures; unusual consumption, pump runtime, inverter cooling, grid quality, actionable alerts and weekly/monthly health summary | Partial legacy alerts only |
| S01 | Multi-mobile enrollment, authenticated primary host, viewer/command requests, synchronized intent/meter events/maintenance/reports, one writer, explicit transfer and partition safety | Not started |
| S02 | Independent controller/background watchdog, heartbeat, offline/stale status, database failure, clock checks, recover after restarts, Android lifecycle/notification tests | Partial |
| I01 | Optional OpenAI read-only advisor, compact validated summaries, ask questions, daily/weekly/monthly/anomaly analyses, cached reports and deduplication | Not started |
| I02 | Secure backend key, no APK secrets, opt-in privacy, strict monthly spending/reservations, token accounting and no automatic tools/physical control | Not started |
| U01 | Three tabs and light/dark themes, readable dashboard, animated energy flow, top-level status and manual controls, correct actual meter budgets | Partial; six demo screenshots exist |
| U02 | Forecast, maintenance and AI integrated with minimal clutter; charts, alerts, camera bill review, home widget/quick controls, explicit demo/simulation/offline/error/loading; accessibility and performance | Not started/partial |
| U03 | Actual emulator/phone screenshot review with populated/empty/error states, small screens/font scale, reduced motion, animation/performance QA | Partial; screenshot workflow exists |
| R01 | CI unit/integration/transport/migration tests, traceability, no live devices or secrets, reviewable branches, on-device upgrade and commissioning evidence, signed release only after owner approval | Partial |

## Checkpoint: commissioning-safety branch

Base: dev at 37353ca. Source changes in this branch deliberately disable legacy unattended inverter setting changes, retain owner-requested validated manual operations, require fresh reports even for manual writes, keep tuner report-only, prevent stale/future fetch use, mark uncertain POST outcomes unconfirmed, and reject malformed numeric values in protected setting validation. New regression tests are included. No breaker switching is added. Existing automatic recommendations remain visible. CI and actual phone verification are pending. Keep F02 open: command ID/read-back serialization, transactional journaling, manual intent across devices, per-setting safety validation and shared authority still require work.

## Next implementation slices (dependency order)

1. Finish foundational data correctness and security; make build/test evidence reproducible.
2. Replace old capped meter ledger with durable transactional storage and a single accounting view; import/confirm bills and physical readings without committing private information.
3. Complete read-only Tuya monitoring, per-field freshness and hardware observation tests; independent polling when inverter API fails.
4. Implement authenticated single controller and multi-phone synchronized clients before allowing any unattended commands.
5. Complete battery estimation, safe policy and replay; separately gate actual switching.
6. Add fixed-site weather and calibrated generation/consumption predictions.
7. Add maintenance tasks, adaptive inspection and equipment health insights; initial completion dates must be recorded, not assumed.
8. Add optional read-only OpenAI advisor, secure backend and enforced spend cap.
9. Refine premium UI throughout, then run complete integrated acceptance, migration and live commissioning tests.

### Meter accounting and observation integration checkpoint

The branch adds a Room v3 append-only meter journal, explicit physical selection, separate calendar and billing anchors, uncertainty bounds, Tuya observation ingestion and the new Energy/Home views and warning path. The old meter estimate is no longer used for operational allowance or switching advice. A new installation or upgrade must confirm the actual meter and reconcile both periods; legacy inferred selections are not silently trusted. The last physical bill and calendar usage must be supplied accurately. Bill import, shared controller, performance optimization, live hardware validation and integrated migration/UI tests remain open. An earlier CI job compiled source but could not resolve SQLite JDBC because Maven Central returned 429; subsequent test results must be checked, not assumed.

### Maintenance integration checkpoint

Room v4 stores inspection and follow-up events. Activity → Maintenance and Home equipment-care summary use the same persisted schedule. The owner requested the first date of 2026-12-10; it is the installation default and may be adjusted only for uninspected tasks. No completion is assumed. Recurring intervals are conservative configurable inspection defaults, not manufacturer-certified intervals. The charging exposure rule requires adequate validated minute coverage and only advances a water inspection, never estimates water level. Independent WorkManager reminders run even without inverter API availability; delivery remains subject to Android permission and scheduling. Weather-adjusted cleaning, ambient-temperature adaptation, explicit warranty/repair records and cross-phone sync remain open. Test and visual verification required.

### Weather data integration
Open-Meteo hourly and daily forecasts and historical radiation use confirmed fixed installation coordinates, explicit consent, separate hourly/daily refresh limits, bounded HTTPS responses, cached results and local telemetry calibration. No provider API key or paid service is required for personal noncommercial use. UI consent and forecast display, live endpoint verification, historical forecast scoring and maintenance adaptation remain open. Cache and coordinates are excluded from legacy preference exports.

### Forecast UI checkpoint
Energy → Forecast and Home outlook show tomorrow plus five further days, reference vs calibrated harvest, planning ranges, retrospective error, outdoor Celsius, precipitation, wind, sunshine and higher-radiation hours. Confirm fixed coordinates and consent before requests; disable and clear cached forecasts. Expired/future cache timestamps and changed site signatures are rejected. Requests are capped hourly/daily, not retried per screen tap. Site changes reset the training window. Manual coordinate confirmation is available; optional one-time GPS setup and live provider verification remain open. Weather is advisory, not a switching input.

### Battery intelligence checkpoint
Energy → Battery and Home provide a separate current-based advisory SOC scenario range, manufacturer-guided explicit full-charge reference, observed vendor SOC, measured charge/discharge and voltage, stable-current backup range, low-voltage exposure, coverage and recent voltage recovery. Live v2 telemetry stores validated nullable battery/PV measurements at the vendor report minute. The controller simulation no longer uses vendor SOC as reserve. Reference and estimate expire or become unavailable on data gaps or changed equipment; no capacity-life diagnosis or guaranteed battery reserve is claimed. Actual battery temperature and manufacturer-specific charging limits remain unverified. Live measurement comparison, visual QA, shared controller, battery-performance learning and commissioning remain open.

### Adaptive equipment-care integration
The equipment-care engine passed CI at 65519a6. Site-bound historical weather and valid v3 inverter temperatures feed persistent inspection reminders, and Activity → Maintenance displays the evidence, archive dates and limitations. Known long dry spells, repeated warming at comparable loads and weather, and high outdoor temperature plus actual charging exposure may advance a due date; missing data never clears an overdue task. Home and temperature alerts distinguish unavailable sensor temperatures from zero. Thresholds are heuristic, not manufacturer-certified. Live verification, independently confirmed curtailment/shading evidence for panel-yield-loss estimates, and explicit warranty records remain open.
