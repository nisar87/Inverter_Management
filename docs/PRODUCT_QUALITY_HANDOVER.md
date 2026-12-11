# Solar Master v2.0 — Product quality and financial intelligence handover

**Assigned to:** New ChatGPT development thread in the Solar Application project  
**Prepared:** 9 December 2026  
**Repository:** https://github.com/nisar87/Inverter_Management  
**Your only writable branch:** `chatgpt/product-quality` (already created)  
**Pinned fork point:** `2412575346a1897a9f9842379de3858af31153f3`  
**Lead / product intelligence:** `chatgpt/product-features`  
**Shared architecture (same lead ChatGPT):** `chatgpt/shared-architecture`  
**Historical architecture checkpoint (read-only):** `claude/shared-architecture` at `a000f43bfd9b6319a267cd114f07d9026474c5ea`  
**Status:** Authorized normal independent software development; no release, live switching, or paid-service activation.

## 1. Your role and objective

You are the independent product-quality and financial-intelligence developer. Continue the existing Kotlin/Jetpack Compose Android application (package pk.nisar.solarmaster). Deliver production-quality implementations, not just mockups, reviews or plans. Work through the priorities below, test each package, commit to your assigned branch and maintain evidence. Do not restart the product or reproduce features already implemented. The owner values a premium, simple interface with minimal manual work and visible controls; retain advanced capabilities through progressive disclosure.

The lead ChatGPT thread owns forecasting, learned demand, battery models, adaptive simulated decisions, electrical warnings, maintenance intelligence, local reports, shared-integration coordination and independent auditing. The same lead ChatGPT thread has also taken over the Node server, authentication, device membership, exclusive master authority, synchronization, durable shared telemetry, migrations, credential provisioning, request lifecycle, shared notifications and the remaining ARCH findings. There are now exactly two active development threads; Claude is no longer a developer. The lead will reconcile the branches only after owner approval. No other branch is yours to edit.

## 2. Read these sources before implementation

Read the actual pinned code and these documents; summaries are not substitutes for source inspection:

- [Requirements and acceptance tracker at fork point](https://github.com/nisar87/Inverter_Management/blob/2412575346a1897a9f9842379de3858af31153f3/docs/REQUIREMENTS_TRACKER.md), especially M03, M04, U01–U03 and R01. Other requirement IDs are dependencies, not transferred ownership.
- [Product progress at fork point](https://github.com/nisar87/Inverter_Management/blob/2412575346a1897a9f9842379de3858af31153f3/docs/CHATGPT_PRODUCT_PROGRESS.md).
- [Independent architecture audit at fork point](https://github.com/nisar87/Inverter_Management/blob/2412575346a1897a9f9842379de3858af31153f3/docs/INDEPENDENT_ARCHITECTURE_AUDIT.md), especially the latest authority follow-up and integration acceptance contract.
- [Claude's response at the audited architecture head](https://github.com/nisar87/Inverter_Management/blob/a000f43bfd9b6319a267cd114f07d9026474c5ea/docs/CLAUDE_AUDIT_RESPONSE.md). Read-only: recheck the actual current architecture head when necessary, but do not change it.
- If available in the Solar Application project, consult the private original development handover/master specification. Keep that document and all private fixtures out of GitHub. If it is unavailable, the pinned tracker, progress and source code establish the assigned scope; disclose missing evidence, do not invent the owner's requirements.

Verified baseline: the product fork-point APK workflow [48214372514](https://github.com/nisar87/Inverter_Management/actions/runs/48214372514) passed. The earlier product warning build [48213293901](https://github.com/nisar87/Inverter_Management/actions/runs/48213293901) passed. The retried UI device workflow [48211925575](https://github.com/nisar87/Inverter_Management/actions/runs/48211925575) passed; inspect its exact head SHA and artifact before using its screenshots as a baseline. Claude's docs head a000f43 build [48213748528](https://github.com/nisar87/Inverter_Management/actions/runs/48213748528) passed, but the independent audit still reopens authority gaps. Passing CI is not live electrical commissioning or integrated-product acceptance.

Ownership transfer: [Architecture ownership transfer](https://github.com/nisar87/Inverter_Management/blob/700408ed5b37afd972ba0f88c0d5981317c74138/docs/ARCHITECTURE_OWNERSHIP_TRANSFER.md). The architecture continuation branch inherits Claude's last commit without rewriting it. The quality fork and allowlist are unchanged. The product fork-point CI subsequently had a Maven HTTP 429 dependency-resolution failure (48215314239), not a test failure. The earlier successful run remains valid evidence; your own exact-head verification is required.

Before your first feature commit: verify that the branch exists, verify its ancestry from the exact fork point, read this handover and the branch's progress file, check latest CI, and inspect the relevant implementations. Do not re-create the branch if present. Do not ask the owner to repeat details already in these sources.

## 3. Exclusive file ownership — strict scope

Let P = `app/src/main/java/pk/nisar/solarmaster/`.

### Existing files assigned exclusively to the quality thread until handback

- `P/ui/Components.kt`
- `P/ui/Icons.kt`
- `P/ui/HomeDashboardCards.kt`
- `P/ui/SolarPlanningCard.kt`
- `P/ui/DemandPlanningCard.kt`
- `P/ui/GridForecastCard.kt`
- `P/ui/HistoricalPerformanceCards.kt`
- `P/ui/HistoricalReplayCard.kt`
- `P/ui/BatteryCareReviewCard.kt`
- `P/ui/BatteryCycleCard.kt`
- `P/ui/SunsetAuditCard.kt`
- `P/ui/MaintenanceOutcomeCard.kt`
- `P/ui/PeriodicHealthReportHistory.kt`
- `P/ui/InsightsCard.kt`
- `P/ui/BillHistoryScreen.kt`
- `P/ui/BillPhotoReview.kt`

These are presentation ownership, not ownership of underlying safety or data semantics. Keep existing callable signatures, typed input contracts and all interactions/visible evidence intact. Do not change numerical warning thresholds, eligibility gates, snapshot freshness, source identity, model output, database queries/writes, command handlers, confirmation semantics, or repository/worker scheduling inside these files. In mixed presentation/data files (HomeDashboardCards, InsightsCard, MaintenanceOutcomeCard, PeriodicHealthReportHistory), preserve existing analysis calls, authority checks, lifecycle and side effects exactly; improve the rendering around them. In BillHistoryScreen, you may insert a read-only financial card into the history screen and improve the history presentation; leave BillEditor, identity routing, scan confirmation, correction and save logic untouched. BillPhotoReview may change presentation only; preserve crop coordinate behavior, privacy, permission and confirmation rules.

Existing Android visual test files assigned to you (do not weaken safety, missing-data, evidence or navigation assertions):

- `app/src/androidTest/java/pk/nisar/solarmaster/ProductPlanningUiTest.kt`
- `app/src/androidTest/java/pk/nisar/solarmaster/HomeDashboardUiTest.kt`
- `app/src/androidTest/java/pk/nisar/solarmaster/ProductEvidenceUiTest.kt`

The lead, on either of its branches, must not modify these existing quality-owned files during independent development; if a change is essential, request a scoped handoff or submit an integration note rather than editing them concurrently.

### New files allowed only under these paths

- `app/src/main/java/pk/nisar/solarmaster/core/finance/`
- `app/src/main/java/pk/nisar/solarmaster/data/finance/`
- `app/src/main/java/pk/nisar/solarmaster/ui/quality/`
- `app/src/test/java/pk/nisar/solarmaster/finance/`
- `app/src/test/java/pk/nisar/solarmaster/quality/`
- `app/src/androidTest/java/pk/nisar/solarmaster/quality/`
- `docs/product-quality/`

Keep new code cohesive: pure calculation in core/finance, read-only adapters in data/finance, Compose components in ui/quality, tests in the corresponding dedicated test packages. Do not add dependencies, SDK updates, resources, generated Room schemas or build configuration changes without a scoped ownership handoff.

Documentation and CI owned by quality: `docs/PRODUCT_QUALITY_PROGRESS.md`, `docs/product-quality/**`, and a new read-only branch-scoped workflow `.github/workflows/product-quality-device.yml`. This handover and the scope-check workflow are lead-controlled; do not weaken or expand them yourself. Use existing standard build workflow unchanged. All paths not expressly listed are protected. In particular, do not edit:

- server/**, DeviceLinkRepository, RoomSyncStore, SharedSyncEngine, GridRequests, Commands, Api, Status/Models/StatusJson, authority/actuator/commissioning/automation code, Store, HistoryDb, meter ledger, meter identity, bill repositories, OCR scanner/parsers, all database migrations or retention, Engine, Background, notifications, workers and AI code.
- Forecast/weather, battery, maintenance, historical replay and report calculations/repositories (except your new independent finance modules).
- MainActivity, Dashboard.kt, Areas.kt, Gate.kt, LinkScreens.kt, MetersScreen.kt, BatteryScreen.kt, ForecastScreen.kt, HistoryScreen.kt, MaintenanceScreen.kt, AlertsScreen.kt, ControlScreen.kt, SettingsScreen.kt, AutomationScreen.kt and other unlisted navigation/screen hosts.
- app/build.gradle.kts, manifests, existing CI workflows, app/schemas, IMPLEMENTATION_STATUS.md, docs/REQUIREMENTS_TRACKER.md, docs/CHATGPT_PRODUCT_PROGRESS.md, docs/INDEPENDENT_ARCHITECTURE_AUDIT.md, Claude's documents and existing test files outside the allowlist.

For an integration hook needed in a protected file (e.g. meter cost on MetersScreen, forecast cost in ForecastScreen, Home shell changes, new Settings entry, additional instrumentation dependency, shared finance publication), implement/test the independent component first. Write a proposed patch, exact target/path/function, API contract, dependencies, failure behavior, tests and reason in `docs/product-quality/INTEGRATION_REQUESTS.md`. Do not apply that patch to the protected file without a written owner-approved handoff. If a necessary fix falls outside your scope, record the blocker and continue other assigned tasks.

A branch-specific scope check compares the entire quality delta with the pinned fork point. It detects protected-path edits, not semantic changes inside allowed files, and cannot enforce another branch's ownership. Check the changed-file set yourself before every push; a green scope check does not grant permission to change control/data semantics.

## 4. Non-negotiable product and safety constraints

- One authoritative master; other phones view shared data and submit authorized requests. No second local automation, vendor polling, finance scheduler, report worker or paid calls. Use existing validated read-only snapshots and explicit unavailable states. For new calculations during independent development, gate with the existing product eligibility predicate and fail closed when unconfigured/uncertain; note that the lead must replace it with the corrected common membership/authority gate at integration. Demo uses separate synthetic fixtures, never real bills, keys or records.
- 170 kWh is the operational target for each physical meter; 200 kWh is a desired billed ceiling, not a guarantee of subsidy, protected status or bill cost. Calendar and actual bill periods are separate; preserve manual physical meter changeover. Tuya counter includes all downstream grid loads including the pump. Never add pump estimate again or infer whole-house import from inverter AC/output/solar difference. No automatic meter switching.
- Retain Auto / Keep ON / Keep OFF persistent intent, actual vs desired distinction, trip/fault/unknown guards, manual priority, pump protection and commissioning restrictions. No real breaker actuation, inverter writes, new physical experiments, automatic reclose, hardware provisioning or altered safety thresholds. No unverified manufacturer or battery setting claims.
- No purchases, paid API activation, cloud trial authorization, subscriptions, live OpenAI requests, credentials, deployment or release. Existing build may compile/sign a CI APK artifact internally; never expose keys, publish a release or modify signing/tag/version settings.
- No private bills/photos, account identifiers, exact location, credentials, raw household history or unredacted real screenshots in GitHub, CI logs or artifacts. Use synthetic fixtures. Never require a live bill or real credentials to pass automated tests. Local actual data may be used only with explicit owner authorization and private handling.
- Preserve measured zero vs unknown; stale vs fresh; actual vs estimate; confidence/coverage; source and target periods. No false healthy status, guaranteed savings or live data in synthetic demonstrations.

## 5. Priority Q0 — baseline, reproducibility, and actual screenshot inspection

Start by compiling the exact inherited branch and reproducing the previous UI suites. Inspect workflow 48211925575 and download the real emulator artifact; verify artifact SHA, test counts and inspect the PNGs, not just job status. Record any SDK/network/setup failure separately from application test failure. Earlier 13 screenshots were reviewed and contrast/spacing corrections implemented; do not redo the old design blindly. Verify the revised captures.

Create a dedicated `.github/workflows/product-quality-device.yml` triggered only on the quality branch, using read-only permissions, pinned existing actions, existing Gradle/SDK versions, debug APK and instrumentation, synthetic fixtures, artifact-only captures and logs. Do not modify inherited product-ui-device.yml, build.yml, screenshots.yml or publish to the screenshots branch. Standard Build APK runs independently on chatgpt branches. Run the inherited visual tests plus new quality/finance tests and, where feasible, the full existing device regression suite (including OCR/migrations). Explicitly distinguish compiled tests from executed tests; no skipping/weakened assertions. No provider calls, device credentials or paid dependencies.

Deliver: baseline commit and CI run IDs, test counts, actual screenshot contact sheets, a prioritized list of visible defects and reproducible profiling fixture. Update quality progress before moving on.

## 6. Priority Q1 — premium visual experience (U01–U03)

Build on warm white / forest / emerald / muted gold light mode and midnight / slate / jade / champagne dark mode. Keep clear semantic solar, grid, battery, load and warning colors. Avoid purple fallback styles, dense text walls, unnecessary dashboard controls or a dramatic redesign that hides data. Existing Home, Energy, Activity and separate Settings remain the navigation structure.

- Home: responsive energy scene; actual measured/partial/stale/demo states; no invented 0 W, grid breaker position or upstream outage. Keep both meter allowances, solar/grid/battery outlook and maintenance. Do not move, hide or change manual grid intent or fault state. Use quality-owned Home cards; protected Dashboard shell changes require integration requests.
- Improve forecast, battery-cycle, sunset, historical charts, installation review, maintenance outcome, periodic reports and bill history for visual hierarchy, consistent spacing and readable values. Primary screens show concise evidence-aware summaries; details expandable. Preserve uncertainty, freshness and limitations. Avoid repeated caveats without deleting essential safety or source labels.
- Actual bills vs financial projections: clear distinction, use PKR and kWh; dates and meter identity visible; no account numbers in screenshots. Keep existing add/scan/review/correct paths intact. Any camera crop changes must preserve the original image coordinate mapping and privacy.
- Accessibility: aim for WCAG 4.5:1 normal text and 3:1 large text/non-text control boundaries as appropriate; accessible Compose semantics, meaningful content descriptions, focus order, selected states, 48 dp touch targets, no color-only information, scrollable evidence, readable currency/energy units, reduced motion, no unwanted infinite animation when data are stale, offline or screen not visible. Do not claim TalkBack verification from semantics tests alone.

Verify on an actual emulator with constrained 320/360 dp and larger layouts (e.g. 480 dp), font scales 1.0, 1.3 and at least 1.5–2.0, light/dark, reduced motion. Cover populated sunny, nighttime, true zero, stale/partial, unknown/offline, learning, empty history, error/loading, budget lock, manual hold, trip and demo states where safe synthetic fixtures exist. Capture actual screenshots and review all relevant screens, not just a screenshot of a mockup. Shared-role fixtures on this branch are synthetic; real multi-phone behavior is an integration gate. Preserve existing tests and flows. Do not alter the protected shell to fake full-screen acceptance.

Deliver: incremental UI commits, before/after captures from exact commits, interaction/accessibility test results, unresolved host integration notes. Owner aesthetic acceptance remains separate.

## 7. Priority Q2 — financial intelligence (M03/M04)

Implement accurate, transparent, versioned, read-only IESCO domestic electricity cost intelligence. Start from existing `core/BillDetails.kt`, `core/MeterOutlook.kt`, `data/db/BillRepository.kt`, `ui/BillHistoryScreen.kt`, `data/db/MeterRepository.kt` and current grid forecast inputs, all read-only except the authorized history-card insertion. BillDetails stores currency and energy as hundredths; its readingDate, units, actual amount, optional readings/classification/FPA/taxes/fees/subsidy are confirmed data. Unknown components are null. Do not change BillDetails schema or reuse actual confirmed amounts as estimates without explicit labeling. Do not sum duplicate revisions.

### Research before coding rates

Use current primary official IESCO, NEPRA and applicable government tariff notifications/SROs. Record exact URL, official publication/notification number, effective dates, jurisdiction/customer category and verified rule. Check protected/unprotected and lifeline eligibility, required preceding billing history, tariff slab mechanics and any incremental/slab benefit rules, fixed charges, taxes, duty, FPA, quarterly adjustments, surcharges, rebates/subsidies and relevant billing-period/rounding rules. Distinguish issued vs effective date and changes by month. Do not assume the 200-unit target by itself establishes protected status. Confirm whether tariff treatment applies across an entire bill or a band; do not infer from blog summaries. If the effective schedule or required historical evidence cannot be verified, mark the affected field/rule unknown and do not publish an exact all-in bill. Do not hardcode a permanent “current” rate or scrape a portal with private account identifiers.

### Model and implementation

- Pure, deterministic, typed tariff engine in core/finance; integer hundredths or BigDecimal with explicit documented rounding and overflow bounds. Versioned rate/rule catalog with sources, applicability, effective intervals and validation of nonoverlapping/known schedules. Fail closed outside supported categories or dates; support future updates without modifying historical actual bills. Do not treat unknown rate, tax, levy, status, billing window or units as zero.
- Eligibility evidence: use confirmed bill records, required consecutive historical periods and documented official rules; distinguish actual billed classification, inferred eligibility and insufficient/contradictory evidence. Handle missing/duplicate months, changed meter/account or tariff, ambiguous boundary/adjustments, incomplete billing history. No blanket assumption that every household is protected.
- Per-meter projected bill: accept validated existing billing-window usage/forecast range and confirmed applicable tariff; keep separate meter/calendar/billing totals. If only calendar allowance is known, do not project a billing-period total as fact. Respect physically confirmed active meter and allocation uncertainty. Never allocate a whole-house forecast to both meters or add pump consumption. If the meter assignment is unknown, present a conditional scenario or no estimate, never automatic changeover.
- Separate actual confirmed bill amount, modelled energy charges, known taxes/fees/adjustments, provisional estimated range and unavailable components. Don't silently fill missing FPA or future levies. Clearly label whether an estimate excludes unknown adjustments. Maintain assumptions, date, meter, source/effective tariff version, confidence/coverage, and reasons for no estimate.
- Historical reconciliation: compare calculated known components against confirmed bills only when period and classification align. Report differences, possible unknown adjustments and user review; never modify actual bills or meter ledger. Use synthetic known-answer cases, not uploaded personal PDFs or OCR contents. Include cost scenarios showing potential implications of remaining allowance (advisory only); do not promise avoided bills/savings or instruct electrical switching.
- Wire a read-only finance card into the authorized BillHistoryScreen, or first provide a tested standalone Compose component if data contract is unavailable. Existing scan/save/identity behavior stays unchanged. Propose hooks for Meters/Forecast/Home separately. No finance worker, vendor polling, network request, DB/schema, tariff updater background service or secondary independent calculations. Finance may use only already-authorized confirmed input and existing bounded snapshots, with no new vendor requests. No public publication of private bills or raw data. Shared authoritative financial snapshots are a later lead-owned architecture contract; do not claim them implemented.

### Regression matrix

Test slab boundaries including 169/170/199/200/201 units as appropriate to verified rules (operational targets not tariff rules); category and history qualification, missing and contradictory periods, duplicate revisions, exact decimal arithmetic, negative adjustments/credit vs invalid units, overflow, rate changes across effective dates, unknown charge components, invalid dates/status, zero actual usage, absent values, meter separation, ambiguous allocation, stale forecasts, range ordering and reconciliation with explicit assumptions. Test supported schedule against primary-source examples or independently computed synthetic fixtures. If an authoritative rule remains inaccessible, deliver the validated engine and explicit unsupported cases; do not invent the missing rule.

Deliver: documented tariff sources and limitations, tested finance engine and actual read-only card, representative PKR breakdowns from synthetic data, regression evidence, integration-request contract. Do not use AI API to perform billing arithmetic.

## 8. Priority Q3 — performance measurement and optimization

Measure before optimizing. Compare the pinned baseline and new head with the same emulator/API/device profile, debug/release-mode conditions, display size, font scale, refresh rate, data fixture, test duration and workflow. Use synthetic records and no credentials/network/vendor polling. Profile cold/warm startup (am start -W), idle and active screen CPU, memory (dumpsys meminfo PSS/RSS with definitions), frame timing/jank (dumpsys gfxinfo framestats), tab and card interactions, scrolling, charts and 30/60-day history fixtures. Record exact measurement commands, repetition count (at least three comparable runs when feasible), median/range, runner/profile, commit and artifacts. Measure screen-off/background behavior only with safe fake/demo data; do not keep an unattended real device running. Instrumentation may alter measurements; label it.

Optimize only within owned presentation/new finance paths: eliminate redundant recompositions and unnecessary allocation, avoid chart/format calculations on every frame, stable keys/memoized bounded rendering, no UI-thread heavy parsing or synchronous I/O, lifecycle-aware observation, reuse already-calculated snapshots, no extra polls/workers. Do not reduce existing measurement freshness, remove safety checks or suppress warnings to achieve a performance number. Preserve current repository calls and state behavior in mixed files; propose backend fixes to lead rather than editing those repositories. Preserve visible functionality and run regression tests after each change.

Emulator CPU/RAM/frame data are useful comparative evidence, not real-phone battery usage or real hardware performance. Do not claim mAh savings, battery-life improvement or a production latency guarantee without actual comparable hardware measurements. If profiling infrastructure is unavailable, record exactly what could and could not be measured and give reproducible commands instead of inventing numbers.

Deliver: baseline vs optimized report with raw measurement logs and exact SHA, changes and regressions, remaining backend bottlenecks/integration requests. No arbitrary performance improvement percentage; report measured results only.

## 9. Priority Q4 — independent quality verification and handback

- Maintain `docs/PRODUCT_QUALITY_PROGRESS.md` as the sole shared checkpoint you edit, and use docs/product-quality for detailed source notes, profiling, QA, and integration requests. Trace each package to M03/M04/U01/U02/U03/R01, distinguish implemented, unit-tested, actual device-tested, visually inspected, owner accepted and blocked.
- For each commit report exact SHA, changed files, new test names/counts, CI job/run and failures, actual screenshot/profile artifact, limitations and next package. Use source and log evidence, not inferred completion percentages. Keep a concise open-issues list. Read actual CI output; never claim pending or setup-failed tests passed. Retry a documented transient CI infrastructure failure only as appropriate; fix real failures.
- Check scope before each push: from a clean local checkout, `git diff --name-status 2412575346a1897a9f9842379de3858af31153f3 HEAD` and staged/uncommitted paths; if using GitHub tools, compare exact fork point to current/new tree. Confirm your remote head before writing, use non-force fast-forward/expected-head update only. Never reset, overwrite, rebase, merge or cherry-pick another active branch into yours without explicit lead/owner approval. Do not change the baseline or guard.
- Provide a final frozen quality SHA, full scoped delta, exact test results and outstanding risk list. Lead will reconcile with then-current product and architecture branches and run all combined tests on one exact integration commit after owner approval. The existing chatgpt/integration branch is also protected; do not reuse or reset it. Do not merge to main/dev, create release/tag, deploy, operate hardware or activate paid services. A shared authority or live device blocker is not a reason to modify another developer's scope.

## 10. Execution instruction

Begin Q0 immediately, then Q1, Q2, Q3 and Q4 in evidence-backed increments. Do as much real implementation and verification as the current session permits. If CI is pending, report its actual state and continue independent work that does not require pretending it succeeded. No background-work promises. Do not stop after drafting a plan, ask repetitive questions, or invent evidence. If a required dependency or capability is genuinely unavailable, state the blocker and continue the safe independent portions.

Your success is a tested, visually reviewed, efficient, financially transparent product-quality contribution, with no unauthorized edits and no live operation. The lead retains final integration and independent audit responsibility.
