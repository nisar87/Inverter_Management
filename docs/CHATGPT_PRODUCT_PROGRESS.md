# ChatGPT product-feature branch

Base: 023ca40dcb77630820e15cfed60511cd5608c8ee. Parallel ownership: independent feature models and screens; Claude owns server, pairing, shared-state sync and command arbitration.

## Package 1 — Nighttime demand and battery feasibility

- New pure Kotlin nighttime model learns completed sunset-to-next-sunrise windows in the installation timezone from up to 28 nights. Requires seven qualified nights, 95% adjacent-sample coverage and at most five missing intervals in a run.
- Half-hour historical scenarios use at least five nights per slot. Sparse edge slots fall back to the whole-night distribution, with fallback minutes shown explicitly.
- Battery scenario compares inverter-output AC demand against estimated usable energy above the owner's existing reserve. No required charge is clamped at 100%; insufficient nominal capacity is a distinct warning. Capacity/efficiency factors are explicit engineering assumptions, not measured health or manufacturer-certified limits.
- Battery refresh calculates and caches the advisory profile (no new worker, external calls or API spend); Battery screen shows a compact summary with expandable assumptions and quality information.
- Local standalone Kotlin smoke checks passed, including a private historical replay. Raw owner telemetry is excluded from Git.
- Eight new unit-test methods cover time-zone independence, incomplete data, duplicates, invalid values, gaps, per-slot learning and battery feasibility.
- CI pending for the branch commit.

### Integration contract / remaining limits

The current telemetry schema has provenance labels rather than installation identities. This package does not authorize physical commands, change charging settings or replace the existing simulation policy. The shared architecture should carry the advisory NightPlan snapshot from the master and suppress independent viewer refreshes. Installation-bound historical migration and future policy integration remain open. The UI intentionally does not present this legacy-history model as a guaranteed runtime or safety interlock.

No host deployment, paid API call, physical actuation, main-branch merge or release.


## Package 2 — Measured performance and prospective forecast scoring

- Independent per-channel integration of adjacent minute observations: PV, inverter output, battery DC charge and discharge. Explicit coverage, missing-run length and sampled peaks. Midnight boundaries counted only once; duplicate timestamps excluded. No invented grid import or monetary savings.
- The Energy screen includes 30 completed days of saved measured history, with expandable day details.
- First actually issued forecast retained per target date, lead day and model kind (reference or calibrated) for 60 days. Scores compare with later ended dates only, at 99% coverage or more and no gap longer than five minutes. An error interval accounts for unobserved energy under the plausible PV limit. Real zero output is supported; no MAPE and no retrospective backfill.
- Existing weather refresh passes its already-read PV observations to the local issuance ledger. No extra network calls. The Forecast screen reports next-day comparison progress and MAE range; at least five comparable forecasts are required before displaying accuracy.
- New computations guard demo and secondary/offline linked roles. This remains local until Claude's master snapshot protocol is integrated. Local timestamps and legacy provenance labels are not trusted source identity.
- Ten new unit-test methods for interval accounting and forecast audit. CI pending. No private measurement records added to repository.

Integration ownership: WeatherRepository.kt, ForecastScreen.kt, HistoryScreen.kt and the new product-specific files contain these changes; shared architecture must integrate authoritative publication/read-only rendering and avoid duplicate refreshes. Existing weather/telemetry collection and physical automation remain unchanged.

### Package 1 verification and package 2 hardening

- Battery/nighttime package CI run 48194752437 completed successfully (Node baseline, Android unit tests, debug build/lint, signed release APK compilation; emulator skipped by existing branch filter, no published release).
- Added guarded master/standalone eligibility to new analysis, no fallback when server configuration remains but its credentials are absent, and explicit awaiting-master night-plan status. The master-sync integration must replace this temporary gate and publish snapshots.
- Preserve the forecast ledger after clock rollback; malformed stored ledgers are not silently overwritten. Clear ledger on site change/consent withdrawal. Added a regression test for clock rollback.
- Package 2 CI and this hardening commit still need verification; no hardware, hosting, API spend or release action.

## Package 3 — IESCO bill scanning (parser)

- Previous product CI runs 48195595925 and 48195802301 also succeeded; no emulator coverage under the old workflow branch filter.
- Inspected the owner's two private single-page bill layouts, including paid and unpaid variants. No customer identifiers, source files, addresses, barcodes or private bill data added to Git.
- Implemented conservative positioned-word extraction for current meter readings, units, reading date, payable amount, printed category, taxes, FPA and subsidies. Repeated bill history, late amounts, tax percentages and unknown fields are not substituted. Conflicts stay blank for review; reading discrepancies warn instead of being corrected.
- Added six synthetic parser tests. Android document picker and bundled local OCR adapter follow in the next commit. Parser CI pending.

### Package 3 — Android bill importer

- Android document picker accepts one PDF or photo at a time. Bounded 20 MB input, bounded bitmap dimensions/pixels, local PDF rendering, photo EXIF handling, temporary cache cleanup, no broad file permissions or uploaded documents. Bundled ML Kit Latin OCR 16.0.1; the SDK may send diagnostic metrics. See Google's Android text recognition and ML Kit terms documentation.
- Bill editor presents editable required fields, category, optional reading/charge details and a mandatory confirmation. New scans replace rather than merge drafts. Existing revision/duplicate guards remain. Provenance distinguishes confirmed PDF/photo/text/manual entries; no Room schema change.
- Demo cannot read or write private bills. The importer is an explicit user action available on authorized mobiles; shared bill persistence will use Claude's synchronization path on integration.
- Added two real PDF/PNG render-and-OCR instrumentation smoke tests using synthetic fixtures. Existing product-branch workflow skips emulator; parser/unit/build/lint CI and actual emulator checks remain to be verified. No actual customer PDFs or OCR output in Git.

### Private layout verification

- Ran the exact committed Kotlin parser (blob hash checked) against Latin positioned words extracted locally from both original PDFs, not against a generic description. Found one staggered-column alignment issue. The corrected parser matched all eight supported printed numeric/date fields and classification on each document (16/16 fields, both categories). This verifies the layout/parser layer, not ML Kit OCR accuracy. No bill text, customer identifiers, values or source PDFs were committed.
- Added two synthetic regression tests for staggered meter values and missing reading date beside a due date. Scanning now clears old drafts immediately and expands extracted optional fields for review. Latest CI pending; bundled OCR render/recognition instrumentation remains unexecuted.

- Added a branch-scoped, read-only GitHub Actions workflow for the two synthetic OCR device tests, without editing Claude's shared build workflow or using signing secrets. Device result pending. The missing-reading-date regression now puts the due date inside the numerical search window to verify the explicit label boundary.

## Package 3 follow-up — camera and meter identity

- All earlier APK/unit/lint workflows completed successfully, including 48198061842. OCR emulator run 48198061929 failed at instrumentation compilation because PdfDocument is not Closeable; fixed fixture with explicit try/finally close. Actual OCR recognition still unverified.
- Added exact account identity normalization, layout extraction and pure routing. Full consumer ID, reference number and serial are required; missing or conflicting identifiers require review. Persist only pseudonymous hashes and suffixes in Room v10. New pristine slots register in scan order; unbound legacy meter history requires an explicitly confirmed physical association. Never infer active changeover selection or create consumption anchors. Registry and bill save share a Room transaction.
- Linked registry writes deliberately blocked until authoritative shared identity/meter allocation is integrated. Claude already modified BillRepository independently: integration must preserve OCR provenance, v10 migration, unique registry rows and server-side atomic registration plus bill idempotency. Do not silently allocate on a viewer.
- Added synthetic identity/registration/migration tests. Camera UI wiring follows. No actual customer identifiers in repository.

### Direct camera capture and account-aware review

- Main Meters screen offers Scan either electricity bill, with no upfront meter selection. Native camera capture writes a full-resolution photo into a narrow app-private FileProvider cache URI; no broad camera/storage permission. Photo preview, four optional crop-edge controls, retake, EXIF orientation, conservative low-detail/contrast warning, bounded OCR and cache cleanup. External camera does not provide live document-edge detection; no barcode assumptions.
- Review reads/corrects all three identity fields, displays matched account or new logical slot, and refuses unmatched/conflicting registration. Existing history requires one explicit association to the verified physical meter; never changes active selection. Mandatory confirmation and duplicate/revision protection remain.
- Registered account/serial suffixes displayed on the meter cards. Raw identifiers are ephemeral draft data; only pseudonymous hashes/suffixes retained. Device capture uses native Android camera intent, not an additional cloud service.
- Linked registration is gated until shared registry protocol is integrated with Claude. Camera preview, OCR and local routing are implemented; latest APK and device CI not yet verified. Added two crop/quality unit tests. Real camera/photo testing still required.

### Identity validation and merge boundary

- Identity implementation commit e32cb79 passed full APK/unit/lint CI (48200079649). The committed parser and identity source blob hashes were checked against a private local Kotlin harness. Both original PDF positioned-word layouts matched all three printed identifiers exactly (6/6), with all eight previously supported bill fields present and no ambiguity. Both registrations resolved correctly when read again in reverse order. This is not a camera/OCR-recognition test.
- Any explicit association, including an unused logical slot while another slot has legacy history, requires physical verification. No reassignment from a partial match.
- Merge requirement: registry account association and the bill record must be one server-authoritative, revision-checked idempotent transaction; use shared identity revisions, preserve unique account/reference/serial keys, reject conflicting simultaneous enrollments, reconcile legacy physical mappings without changing usage anchors. Do not enable independent linked-phone registration. Preserve scanned provenance and database migration. The local standalone registry is not a substitute for synchronized server identity.

## Package 4 — Battery-care evidence

- Completed bill OCR workflow 48200565716 passed both synthetic Android PDF and PNG recognition tests. The native photo capture flow still needs physical phone acceptance; shared registry remains pending.
- Added master-only, cached historical battery-care review reusing the battery repository's already-read samples. Completed local dates only; current and voltage jointly validated, duplicates/gaps excluded, separate coverage and missing-run evidence. No measured SOC, health/life percentage or electrolyte claim. Observed discharge Ah divided by nominal Ah is explicitly not a lifecycle prediction.
- Distinguish sustained low voltage while discharging (five consecutive measured intervals) from resting voltage or isolated spikes. Repeated days must qualify at 95% coverage with no gap over ten minutes. Owner-entered charging-current limit is used only when not awaiting profile confirmation; absent limits stay unknown. No thresholds, schedule or commands changed by this advisory report.
- Maintenance screen shows concise evidence and expandable details; master snapshot distribution is still an integration requirement. Seven new unit-test methods. CI pending.

## Package 4 — equipment lifecycle records (data layer)

- Added independent Room v11 service-book tables: one active record per equipment category (battery bank, inverter, panel array, breaker), optional owner-entered purchase/installation dates, purchase price and recorded warranty end. Unknown stays unknown. Warranty display is a date reminder, not a claim of eligibility.
- Append actual inspection, service, repair, issue and explicit resolution events. Repairs never silently close outstanding issues. Replacement retires the old asset and links the new one in one transaction; old records and open issues survive. Optimistic revision checks, unique active slot and resolution constraints, FK protects service history. No automatic changes to the installation profile, automation or electrical settings.
- Shared mode gated until authoritative equipment record synchronization is integrated; no independent writes from paired phones. Five policy tests and a SQLite migration/retirement preservation regression. UI integration follows. CI pending.

### Equipment service book — Android review flow

- Maintenance now opens a dedicated service book. Owner enters known equipment name, purchase/installation dates, purchase cost and recorded warranty end. Missing details remain unrecorded. The screen displays recorded warranties within 30 days, active equipment and unresolved issues, and expandable old and current service history.
- Explicit actual-event confirmation for registration, inspection, service, repair, issue resolution and replacement. Retired records remain visible separately, including issues unresolved at retirement. No automatic profile changes or health-anchor resets; owner must review the actual installation profile after replacement.
- No new API, background worker or paid service. Local records require standalone mode until shared registry integration; the master-produced battery-care snapshot likewise requires shared publication. Latest unit/build/lint and visual device acceptance pending.

### Device database upgrade QA

- Previous camera and meter-identification head 8f4330b passed full CI (48200931599); OCR emulator passed at 207fe15 (48200565716).
- Corrected the existing real Android v4 upgrade test to include v9→10 and v10→11. Added a v10 fixture verifying preserved meter identity, unique active equipment, atomic retirement/replacement and unresolved issues surviving close/reopen. The branch-scoped device workflow now runs both OCR and upgrade test classes. Latest device and APK CI pending.

### Verified device milestone

- At 1b0ae32, product OCR and database upgrade emulator workflow 48202162450 completed successfully. APK workflow 48202162415 was still in progress at this check; do not infer its result.

## Package 5 — Historical automation replay

- Added an independent pure-Kotlin historical policy assessment and on-demand Energy card. Reads only qualified saved inverter telemetry for up to 30 completed dates ending at the latest recorded day; exact two-minute evaluations and one-minute coverage, duplicate/invalid/missing observations excluded. Every missing intervening minute ends the scenario segment. No future dates, fabricated zero readings, or reported SOC as reserve.
- Evidence-only mode passes unknown breaker/pump/reserve/allowance into the existing pure decision engine. It cannot support a switch from legacy inverter history. Reports measured coverage, stable-solar candidate checks and sustained-deficit checks (not continuous durations).
- Separate explicit hypothetical exercise uses the existing policy, timing, shortfall classifier, dwell and transition limits: fixed 80% hypothetical reserve, default policy 45% required reserve, sufficient fixed meter allowance, healthy known breaker, assumed clear pump, grid initially ON in each independent contiguous segment. Missing actual inputs are not backfilled or presented as observations. Requests are hypothetical, not confirmed events, and no counterfactual savings or real operating durations are calculated. Historical faults, manual instructions and dynamic reserve are not reconstructed.
- Eight new regression tests cover missing control evidence, sustained deficit, short clouds, missing intervening minutes, duplicates and invalid channels, date bounds, deterministic ordering and empty history. CI pending.
- No changes to shared command/controller files, physical control, vendor polling, database schema or server. Master/standalone only, using the existing product gate. Future architecture integration should distribute a master-produced report and add source-bound archived full policy-input snapshots if genuine decision replay is required. Raw private history remains outside Git. No deployment, API spend, release or branch merge.

## Independent architecture review

- Audited Claude checkpoint 088e99a and verified both CI jobs plus 8 real-server JVM tests with no skips. Findings and regression requirements are in `docs/INDEPENDENT_ARCHITECTURE_AUDIT.md`; architecture branch is unchanged. Production/merge acceptance withheld until authority and synchronization issues are corrected. Both sides must preserve v10/v11 Room and atomic shared identity/bill registration.

## Package 6 — Hourly solar planning (W03)

- Forecast card now shows tomorrow's strongest two-hour radiation window and a compact hourly chart, with optional Celsius/cloud/rain and approximate hourly energy details. Uses preceding-hour radiation endpoints 01:00 to next midnight in the fixed installation timezone, checks full 24-hour coverage, invalid/duplicate values and daily/hourly consistency. Hourly energy is explicitly an allocation of the existing daily reference or learned estimate, not independently modeled harvested energy, spare watts or guaranteed appliance capability. Stale forecasts do not supply a suggested window.
- Eight pure Kotlin regression tests for midnight boundaries, exact daily allocation, deterministic adjacent window, missing data, inconsistent series, unknown vs zero, and optional invalid weather. CI pending.
- Weather refresh now checks the existing master/standalone product gate before acquiring or publishing forecasts. Shared authoritative forecast/site settings, on-device visual verification, grid-demand scenarios and actual measured forecast acceptance remain open. No new network service, paid API, hardware command or schema change. No Claude-owned source modified.

### Verified historical replay

- 464887a build run 48203541037 passed Node baseline, Android unit tests, debug build/lint and release APK compilation; emulator skipped by its branch filter. At dae558a the eight hourly-planning unit tests passed in run 48204379496; final build/lint status still pending when checked.

## Package 7 — Historical daily demand and solar overlap scenarios (W03)

- Learn completed 24-hour local inverter-output demand from up to 28 dates, at least seven qualified days, 95% day coverage, no gap over five minutes and at least seven qualified observations per hourly slot. Adjacent valid minute endpoints include next midnight; duplicate and invalid readings excluded. Small gaps explicitly widen historical scenarios. Daily historical range and hourly typical profile are independently summarized.
- Retrospective chronological validation trains on earlier days and scores fully observed later days only; no extrapolated target or claim of prospective validation.
- Forecast screen now presents automatic tomorrow demand, coverage, hourly demand/solar bars and expandable evidence. Fresh learned PV harvest may be compared using an explicitly illustrative 90% PV-to-AC conversion, no energy shifting, no grid-only loads. The sum of hourly gaps is a planning scenario, not predicted grid import, bill units, battery runtime or actual savings. Current meter outlook remains independent.
- Analysis is cached for one hour, inside existing master/standalone weather refresh, no additional worker or network request; bounded database read, guarded configuration and authority. Master publication of this product snapshot and source-bound history remain integration requirements. No shared architecture files or control paths changed.
- Nine new pure Kotlin tests for exact energy, sparse/invalid/duplicate data, gap uncertainty, chronological validation, future samples, real zero demand and solar comparison. CI pending. Visual and real installation acceptance pending.

### Hourly planning build verified

- dae558a workflow 48204379496 completed successfully, including Android unit tests, debug build/lint and release APK compile; android-device skipped. No release published.
- c1cd4e0 workflow 48205167007 pending at this checkpoint.

## Package 8 — Product design and device review foundation

- Replaced the dark purple accent with the specified midnight/jade/champagne palette, retaining semantic battery/grid/load/error colors and warm light theme. The selected accent remains a darker jade for white label contrast. Removed a hardcoded purple history chip. Charts use fewer readable axis ticks at compact width or increased font scale; detailed hourly rows remain accessible.
- Added four actual Compose instrumentation tests for populated light, dark 320 dp / 1.3x text, stale forecast and insufficient history. Tests render synthetic planning components only, exercise expandable evidence, verify empty/stale state text, and save actual emulator screenshots. This is not a complete Home/Forecast screen visual audit.
- New branch-scoped read-only UI workflow: debug keys, synthetic data, artifact-only screenshots, no production keys, release, force-push or shared screenshot branch. Actual results and visual inspection pending. Original dev screenshot workflow is untouched.
- Updated product branch requirements tracker with specific build/device evidence and outstanding gates; Claude's tracker edits must be reconciled at integration, preserving both sides. No shared architecture branch or live hardware changes.

### Product UI device and build verification

- Daily-demand package c1cd4e0 CI 48205167007 passed. Theme/UI checkpoint 3055c61 build 48205458373 and device workflow 48205458470 passed. Device log reports OK (4 tests) and six actual PNG files pulled from the emulator. Visual inspection of these files is still pending; this does not certify the full application.

## Package 9 — Whole-house grid consumption planning (W03/M04)

- Independent pure model qualifies up to 28 completed local dates from the actual Tuya cumulative counter. Same breaker epoch only; meter-selection changes do not alter total downstream grid consumption. Require bounded midnight readings, no duplicate/reset/invalid contributing sample, no gap exceeding two hours, at most 1 kWh combined midnight uncertainty and seven qualified days with one in the past three dates. A cumulative increment is not a pump estimate; grid-only loads are already included. No fabricated zero or inverter-subtraction proxy.
- Six-day historical percentile baseline; optional temperature/radiation analog model requires at least 12 earlier matched days and five later exact-boundary holdout days. Both candidates evaluated on the same holdout; adopt weather only if MAE improves at least 15% and 0.10 kWh. No extrapolation outside observed feature ranges; three nearby analogs, expanded range, and historical fallback when stale or unsupported. Retrospective test not prospective accuracy.
- Added forecast summary with expandable six-day evidence. No allocation to a particular meter, inferred bill cost, guaranteed savings or command inputs. Existing meter allowance, selection and tariff workflows unchanged. Local journal identity is a single recorded fingerprint, not full synchronized installation provenance.
- Ten new unit regression tests; CI pending. No new network calls, background worker, vendor API, schema or Claude-owned file changes. Shared master report, prospective grid forecast scoring and real measurement acceptance remain open.

## Package 10 — Evidence-based battery energy recovery

- Existing explicit full-charge confirmation now retains a bounded, configuration-bound local reference ledger. No automatic full detection, new calibration workflow, extra device poll or battery discharge request. Explicit reference clear resets optional comparison references, not raw inverter observations. Corrupt ledgers fail closed; duplicates and clock rollback cannot create references.
- Compare neighboring full references only when 6 h–7 days apart, within 14 days of data, continuous minute voltage/current measurements, comparable low-current reference endpoints and at least 10% nominal energy throughput. Integrate DC charge/discharge Wh and Ah from actual observed channels. Require three valid cycles for a typical apparent recovery ratio; a ratio over one flags inconsistent evidence and suppresses the aggregate, never clamped or hidden.
- New battery card exposes measurements, exclusions and reference count, without interpreting reported SOC as measured capacity, diagnosing health, changing the existing reserve estimator or authorizing commands. No manufacturer-specific settings inferred. Existing battery history reused with a 15-minute cache and product authority gate.
- Eight pure Kotlin tests; CI pending. Local optional ledger has no shared publication or installation-bound imported telemetry yet. Actual full references, calibrated shunt/temperature and independent capacity/AC-efficiency validation remain open.

## Package 11 — Home redesign / evidence-safe energy overview

- Replaced the legacy Home narrative and fixed-width overlay with a responsive evidence-based energy card and an animated central junction. Uses source and transport freshness (3 minutes), actual nullable PV/AC input/load/current/voltage channels, explicit partial/missing/stale/demo states. Does not infer breaker position from inverter AC or present legacy default numbers as measurements. Stale data do not animate; reduced motion and inactive paths do not create infinite transitions. Battery DC watts are an estimate from jointly valid voltage/current, not reported SOC or a direct AC efficiency reading.
- Home keeps existing grid intent/simulation component unmodified and accessible when inverter data are unavailable. Demo returns before real records/controls are rendered. Both physical meter allowances use the existing current ledger guard; compact planning card shows tomorrow solar, Tuya grid scenario and night battery readiness from previously calculated snapshots only, and navigates to the full pages. Maintenance remains one summary. Removed unverified solar-value estimate from Home; provider totals explicitly labeled.
- Seven new pure JVM regression tests covering freshness, missing/nonfinite channels, measured zero, contradictory battery currents, direction and explicit demo isolation. CI pending. Actual screen/device screenshots and broad visual review follow. Claude also edits dashboard controls; merge must preserve his newer GridControl/role semantics and onboarding exactly, replacing only the Home layout and evidence projection. No server, command, equipment or vendor API change.

### Home device review suite

- Added four actual Android Compose tests: populated light energy, dual allowances and navigation; compact dark with 1.3x text and missing fields; stale readings with no fake zero/physical breaker position; actual DashboardScreen demo gate. Existing four planning tests remain in the same branch-scoped workflow. Seven Home screenshot captures planned; artifact-only, synthetic, no real credentials. CI pending.
- The current battery-cycle build 48207282067 passed JVM tests at the time of this update; final build status still pending. The earlier grid build 48207005911 passed JVM tests. Do not assume remaining CI jobs passed.

### Product self-audit: weather/meter lock ordering and source identity

- Source review found a lock inversion: MeterRepository.refresh holds a Room transaction while reading synchronized WeatherRepository.historicalWeather; synchronized WeatherRepository.refresh reads Room. Replaced the historical read path with a nonblocking immutable published archive view stored as a single preference value. No acquisition lock, network or database access in the historical reader. Cached legacy archive is republished on the next ordinary refresh. Site consent, matching key, expiry, chronology, training epoch and unchanged publication are checked. Three JVM regression tests cover these selection guards. The lock-order correction is source-based; deterministic concurrent Android/Room stress testing is still open.
- Grid forecast now requires the recorded breaker fingerprint to match the currently configured device. The published estimate carries source fingerprint, configuration generation and production time, and both Home/Forecast hide it when mismatched or over six hours old. No changes to Claude's shared repository, schema or control paths. Shared device identity remains an integration responsibility.
- Grid forecast 74cdeb2 APK CI 48207005911 and battery cycle d287a97 APK CI 48207282067 both passed. Home and device suite remain pending.

## Package 12 — Recorded maintenance outcome review (H03)

- Read-only on-demand comparison anchored to actual SERVICED inspections or service/repair entries for the active panel/inverter asset. Fixed seven completed local days before and after, service day excluded; configuration/site history boundary, known installation/replacement and overlapping recorded interventions prevent comparison. No searching for favorable dates or automatic records.
- Panels: complete measured daily PV/output/DC throughput and comparable outdoor weather/output/battery energy, one-to-one matched dates, normalized harvested yield versus horizontal irradiation reference (not measured plane-of-array performance ratio). Cooling: matched outdoor weather, hour/load/PV/charge/discharge/mode and fault-free observed inverter-temperature bins; at least 20 observations/bin and two distinct hours. Three distinct day pairs required. Report signed paired change including deterioration; no causation, soiling measurement, guaranteed savings or diagnostic conclusion.
- Only validated v3 live telemetry, not unbound legacy imports. Weather comes from existing immutable local archive; no new provider call or worker, no journal/schema/control change. Data and site provenance still local and cannot rule out unrecorded changes, curtailment or shading. Shared authoritative publication and actual service acceptance open.
- Nine JVM regression tests: windows, other services, configuration epoch, exact panel matching, duplicates, invalid data, changed conditions, signed decline, cooling bins and minimum observations. CI pending. Linked records depend on Claude integration.

## Package 13 — Sunset battery readiness scenarios (W03/B02)

- Reuse current anchored reserve, learned nighttime demand, today's cached weather and existing 14-day battery samples. Before sunset only, at least 30 minutes and at most ten hours remaining. Three distinct historical dates with similar outdoor radiation/temperature, sunset duration and initial five-minute battery voltage/current; every current interval through historical sunset must be valid. Duplicate/missing channels invalidate the analog, never use reported SOC. No additional network request, history query, worker, discharge test or settings changes.
- Propagate each historical charge/discharge path from present reserve bounds using the existing capacity/charge-efficiency sensitivity factors and explicit drift margin; ordered saturation at full/empty. Range across qualified historical scenarios and median typical case, not a calibrated future SOC or statistical guarantee. Compare against the unchanged nighttime reserve requirement, including requirements exceeding 100%; no control use. Existing battery estimator remains untouched.
- Battery screen and Home show conditional sunset readiness and detailed comparable-day throughput. No current charge presented as a sunset forecast. Cache for at most five minutes with current anchor, site, weather, demand and charge guards. Legacy inverter history is not yet installation-bound; current/voltage and daily weather cannot establish identical historical load, charging source, ambient conditions or starting SOC. Real prospective validation and shared publication remain open.
- Eight pure JVM regression tests for measured paths, ordering, missing/duplicate samples, weather/initial matching, stale anchor, daylight, shortfall and bounded scenarios. CI pending.

## Package 14 — Prospective whole-house grid forecast audit

- Freeze the first published prediction per future date and lead (1–6 days), keeping the contemporaneous baseline and selected weather scenario together. Weather must still be fresh at issuance; stale weather falls back to baseline. No backdating, same-key replacement, malformed/duplicate ledger recovery or clock rollback issuance.
- Score only completed target dates against the already-qualified cumulative counter intervals. Report bounded absolute error, signed bias, planning range coverage and paired baseline/weather comparison on identical targets. Real zero counts. Missing, duplicate or excessively uncertain actuals remain unscored. Keep 28 days of local target evidence, 210-record bound; source fingerprint, journal epoch, installation and training configuration bind the ledger. No additional network, Room query, worker, automatic model selection or actuator input. The preference write follows existing local async persistence; server-authoritative durable issuance and independently trusted time remain open.
- Expanded Grid forecast evidence shows counts and lead-specific comparison. Nine new JVM tests; CI pending. No prospective real measurements claimed. Local issuance depends on successful ordinary refresh; when the current model cannot publish, retained historical accuracy is not surfaced until another valid forecast.
- Verified maintenance APK 48208655018 passed. Home/reliability APK 48208155886 and UI 48208155467 passed, with two sets of four instrumentation tests and 13 screenshots pulled. Visual inspection pending. Sunset unit/debug/lint passed at this checkpoint; final status pending.

## Package 15 — Prospective sunset current-path validation

- Freeze first newly produced sunset outlook per local date and 30–119, 120–239 or 240–600 minute lead band. Save historical charge/discharge Ah scenario bands, exact target and estimate-reference minute, and distinct analog count. Never backdate a cached outlook, replace a first issuance, or use vendor reported percentage as validation. Keep at most 14 days / 45 rows, bound to current profile, installation and training generation.
- At least two minutes after the frozen target, integrate actual adjacent valid charge and discharge current endpoints. Use only live_verified_v3 observations from the same existing BatteryRepository history query; legacy imports remain eligible for the older advisory analysis, not prospective scoring. Score separate absolute error, signed bias and range membership per lead. Missing, contradictory or duplicate measurements stay unscored. No additional DB query, worker, vendor API, setting change or model tuning. Cache empty/non-new updates for ten minutes; UI guards age and configuration. Local timestamps and async private preference durability are not server-authoritative.
- Expandable Battery validation card. Current-path validation is not independent SOC, measured capacity, efficiency or real backup runtime. The interval can begin up to two minutes before issuance and historical analog horizons can differ by 30 minutes; explicit limitations. Eight new JVM tests, CI pending. Source-bound shared evidence and real prospective observations remain open.

## Package 16 — Evidence-based installation review and anomaly cues (H04)

- Replaced legacy Insights presentation (unanchored reported-SOC backup, unmatched battery throughput interpreted as health, partial today vs full prior solar, inferred AC loss treated as grid outages) with rolling seven- and 30-completed-local-date evidence. Previous seven dates remain comparable only when both weeks have all measured intervals. Raw history and existing battery/Activity pages retained. No health percentage, current physical grid state or tariff inferred.
- Reuse the existing bounded History database query and cache for both legacy measured history and verified-v3-only review. Exact date denominators, observed partial subtotals and measured zero distinguished from no history. Known site/training/battery epoch dates excluded. Duplicate dates, malformed channels and future dates rejected.
- Demand cues require at least three earlier complete same-weekday dates and at least two distinct recent dates with both 30% and 1 kWh increase. Solar cues use latest eligible archive (max nine days lag), seven comparable dates, at least five earlier reference days with matched horizontal irradiation, temperature and complete PV/output/DC throughput. At least two dates with 25% and 0.10 normalized-yield decline. No causal diagnosis, automatic maintenance change, hardware or AI use.
- Automatic review on opening Energy and refresh every five minutes while visible, plus manual refresh. No independent secondary analysis, new background worker or paid calls. Actual scheduled weekly/monthly shared delivery remains an integration requirement. Legacy v3 telemetry is not yet installation-bound, so commissioning and real-world validation remain open.
- Nine new JVM regression tests. CI pending. Existing forecast-validation unit suites passed; final APK results verified separately. Sunset readiness 48208994346 and product UI workflow 48208994307 passed.

## Package 17 — Actual screenshot inspection and accessibility refinement

- Downloaded artifact 16239123529 from successful Android UI run 48208994307. Inspected all 13 actual 1080×2209 PNGs in the artifact: populated/stale/learning forecast, light Home, compact dark Home, demo, meter and planning states. Synthetic fixtures and 320 dp constrained component tests, not a full live phone review.
- Found dark action foreground #087A59 against #14242D at approximately 2.98:1 contrast; changed Material primary to #79E1B2 with dark on-primary (~10.02:1 on the card, 11.85:1 filled). Light text uses stronger #0B6B49. Explicit manual-control fill and white label preserved. Removed inherited purple meter progress track. Compact energy nodes use less padding and equal row height; explicit em dash and “No reading” instead of splitting a long unavailable word. Shortened primary planning caveats while retaining detailed evidence and essential limits.
- Added five actual Android Compose tests for repeated anomaly evidence, compact monthly/weekly selection and incomplete totals, secondary unavailable state, stale-weather grid baseline/paired audit and sunset current-path audit. Both light/dark Material and manual-control contrast targets tested. Existing eight tests retained, updated missing-label checks and scrolled demand capture. Expanded isolated artifact-only workflow to collect evidence screenshots.
- Grid prospective audit 48209905746 and sunset prospective audit 48210141209 fully passed APK CI. New review and revised UI CI pending. No physical control, shared architecture edits, deployment or paid request. Visual reinspection of the revised captures and broad performance/accessibility QA remain open.

## Package 18 — Automatic calendar installation summaries and quiet digests (H04)

- Existing two-hour MaintenanceWorker invokes a small independently gated product hook (no extra scheduler). Latest ended Monday–Sunday week and prior calendar month, including 28/29/30/31-day month lengths, eligible 12 hours after closure. Read-only verified-v3 measured intervals; exact denominators and observed subtotals; known training/battery change dates excluded. No historic backfill of missed periods. No paid AI call, vendor API request or hardware path.
- Reuses the installation review analysis as of each period's ending date. Demand cue refers to final seven days; solar comparison only if its complete seven-date window lies inside the report. Coverage precedes repeated demand and solar cues; limited comparisons explicit; no health verdict. First report is frozen even with incomplete evidence, not silently rewritten or reissued. Keep 7 weekly and 3 monthly summaries in an atomic private preference commit with strict versioned codec and identity binding; corrupt data fail closed. No raw IDs or secrets in payload.
- Energy → History displays retained reports and expandable evidence. Optional low-importance private notification off by default, one stable ID per period kind, only after first durable save and current authority check; does not mute or change electrical alarms. Crash after save may lose notification delivery; no duplicate local retry. Shared reports, deduplication across master transfer, trustworthy server time and actual notification delivery not yet implemented.
- Nine JVM tests for calendar/leap-month closure, coverage, date/epoch, pattern anchoring, retention, first issue and codec corruption. CI pending. Shared ownership: ONLY a guarded report hook in Background.kt, preserve Claude's lifecycle and worker gates during later integration. Do not blindly replace his file. No changes to the architecture branch, database schema or physical commissioning gates.

## Package 19 — Lower history-processing allocation and prioritized maintenance reminders

- HistoricalPerformance now uses a bounded minute-indexed array and duplicate bitset (at most 86,401 slots for 60 Karachi dates) instead of grouping every observation into timestamp lists and allocating two four-value lists for every integrated minute. Preserve input validation, ambiguous duplicates, separate channel coverage, measured-zero semantics, trapezoidal energy, midnight endpoints, daily peaks and missing runs across dates. Three independent reference regression tests cover randomized irregular/invalid input, 60-day dense history and empty/boundary cases. No measured CPU/RAM/battery savings claimed until on-device profiling.
- Existing maintenance worker handles due reminders before optional report analysis, preserves retry semantics, and propagates cancellation instead of swallowing it. No new job. Claude owns lifecycle/authority reconciliation; carry the guarded report hook/order into the integrated worker.
- Replaced multiple due-task notifications with one tagged digest, unresolved issues first, then overdue, then routine. Daily per-task seen state suppresses repetitions; a newly due task or new unresolved state still notifies. Completion changes the visible digest silently; dismissed digest does not reappear for the same already-seen tasks until next day. Retain per-task Activity log and notification channel preference; no alteration to electrical fault/overload alert behavior or completion/scheduling. Tag prevents collision with older numeric inverter-recovery IDs. Existing legacy notifications are not cancelled by raw numeric ID (could dismiss an unrelated warning); they may remain until dismissed. Local preference persistence is not a cross-device delivery guarantee.
- Five policy regression tests plus three accounting reference tests, CI pending. The previous revised UI run 48211925575 failed during Android Emulator SDK ZIP preparation (no evidence of a test failure from that run); latest combined UI verification still required. Actual resource profiling and Android notification permission/delivery tests remain open.

## Package 20 — Evidence-aware alert states

- Tri-state alert evaluation (active / clear / unknown). Unknown/stale/missing measurements retain an existing warning and interrupt pending sustained conditions, rather than falsely report recovery or repeat an old electrical condition. Fresh valid observations still use the existing configured numerical thresholds and repeat intervals. Explicit disabling retains existing behavior. No actuator, command, tariff, charging or protection-setting changes.
- Strict AC/PV voltage, frequency, fan and DC power field eligibility added to existing API parser. A real 0 V is distinct from malformed/missing AC. Source/transport time and nullable measured channels gate warnings; valid old timestamps remain usable for the offline warning. Legacy advisor daily stats receive only fresh qualified input. The current parser retains legacy numeric fields for compatibility, with missing markers; shared serialization must retain these markers at integration.
- Reworded inverter AC input changes so they no longer assert physical breaker position or upstream utility outages; stopped appending inferred outage intervals from inverter AC transitions (old records retained). Fault/recovery messages avoid unverified battery settings or wiring instructions. Reported SOC remains explicitly uncalibrated. No thresholds certified by this change.
- Seven regression tests cover unknown/clear transitions, repeat, sustain, clock rollback, stale source/transport, true zero and raw parsing. No physical-device warning acceptance claimed. Current monitoring is still phone-local and cannot serve as an electrical protection system.
- Ownership: changes to Api.kt and MaintenanceRepository.kt/Background.kt overlap architecture work. Preserve Claude's authorization, vendor exclusivity and lifecycle changes when reconciling; copy only the validated parsing/notification hooks. No architecture branch edit.

### Alert metadata separation self-review

- Added a separate nullable `Status.alertMissing` list: raw optional alert field validation must not expand the existing `missing` list consumed by automation-required-field checks. Missing metadata in a legacy/shared snapshot fails closed for those optional raw warning inputs; already validated nullable measured channels remain usable. Strict AC-known parsing retained. An eighth alert regression tests this distinction. Exact shared Status codec must carry the new field or preserve its unknown state; this is an integration requirement, not a new authorization path.
- Package 19 run 48212810902 passed JVM unit tests (including the eight new cases) when checked; debug build and final APK pending. Package 20 initial build 48213207812 running. Retried the SDK-download-failed Android UI workflow 48211925575; no revised device results claimed yet.

## Owner addition — adaptive battery recovery (9 Dec 2026)

- New B03 pure shadow episode tracking: measured unavailable inverter AC for >=30 min (not proof of upstream outage), then >=3 min stable accepted AC with confirmed closed healthy breaker. Distinct source timestamps and bounded monotonic gaps; duplicate/unknown, manual hold, changed profile/source and process restart cannot establish continuous interruption. No requests or physical settings changes.
- Hypothetical base 10 A / tiers 20,30,40 A (not assumed supported or safe). Use current-based lower reserve, present load and qualified night demand; shorten planning horizon only with fresh fixed-site weather and two consecutive useful irradiance hours, not sunrise alone. No forecast Ah credited, no assumed solar-to-battery split. Return base scenario on recovered reserve or bounded 90-minute episode; if insufficient, explicit review. Full-charge reference approaching existing expiry prevents solar deferral; not a manufacturer charge schedule. Entered caps only lower the scenario ceiling; unknown battery temperature/AC-specific and combined charging limits prevent operational approval. Actual charging-current command remains excluded.
- Existing BatteryRepository explicit full reference now has an additional stricter live-source binding for recovery, retaining the original local anchor/analysis. Only live_verified_v3 cache after owner review, no imported anchor silently used; source change invalidates recovery proof. The existing poll feeds a read-only Battery screen preview; no added worker, settings read, vendor or paid API. Requires combined authoritative source/lease integration and real electrical commissioning before any live control.
- Seven JVM regression cases for continuous interruption, stable return, duplicate/gap/identity failures, sunrise/cloud/unknown demand, full-reference review, caps, timeout and restoration. No quality-owned card touched. CI pending; product branch remains isolated.

### Recovery policy review follow-up
- A dawn scenario now bounds the displayed boost window by the shorter qualified solar planning horizon as well as the episode cap; target shortfall is explicit. Present PV headroom and simultaneous charging must be observed on distinct continuous samples for at least three minutes, with reserve already above the protected floor, before a shorter 60-minute present-conditions scenario is considered. It never asserts solar-to-battery attribution, never reduces the protected floor, and is refused for full-reference review. New JVM case and dawn duration comparison.
- Recovery full-reference binding now uses an explicitly captured post-poll local source, including link credential and authority generation. A cached Engine.status alone cannot establish the reference; recovery/re-pair/transfer/profile/source changes require a new review. Still simulation only; actual supported utility settings, combined current and safe thermal/voltage limits remain unverified.

### Recovery follow-up — provisional solar deferral
- Exact initial recovery head 2cc9d579e353d504f1e32e6c2d3629defe1ded04 passed server/JVM/build/lint 48224628137; emulator job skipped. Solar-dependent reserve reached is now explicitly provisional at the hypothetical base current; a delayed forecast, increased demand or lost measured headroom can raise the scenario again without extending the original recovery deadline. Permanent non-deferred target and expiry still finish; no command, new poll or equipment limits changed.
- Two new JVM regressions plus updated dawn/observed-solar assertions; B03 tracker updated. Exact follow-up CI pending. No quality-owned source or branch touched.

### Finance integration — local registered identity bridge
- Added read-only private identity digest from the uniquely registered bill identity (all three validated identity hashes plus its slot). A missing, duplicate or malformed registry returns no digest. No inferred account, physical selection, new registration, schema change, raw identity, server publication or finance arithmetic.
- Repository adapter requires a configured link, secure local storage and a caller-supplied live controller permit before, during and after its transaction. It is deliberately not wired to the older product-branch link authority. At combined integration, use the architecture branch's fresh controller permission as the callback and pass the resulting digest into BillingEvidenceRepository's explicit owner-review flow. A never-registered linked account still requires an approved registration workflow. Two additional JVM test cases; exact CI pending.
