# Product quality — progress ledger

Owner: new ChatGPT thread. Branch: `chatgpt/product-quality`. Frozen fork point: `2412575346a1897a9f9842379de3858af31153f3`.

Read [PRODUCT_QUALITY_HANDOVER.md](PRODUCT_QUALITY_HANDOVER.md) before writing code. No other branch or global tracker edits.

| Package | Requirements | State | Evidence / remaining |
|---|---|---|---|
| Q0 baseline and CI | U03/R01 | Verified baseline | Exact Q0 33/33 Android device tests, APK and scope passed. Inherited artifact hash and visual review documented. |
| Q1 premium UI and accessibility | U01/U02/U03 | Device verified in part | 37/37 earlier full suite; strengthened tab regression exposed residual overflow. Measured-label fix pending device retest. |
| Q2 IESCO financial intelligence | M03/M04 | Unit verified | 26/26 finance JVM tests passed; actual bill history UI and single-meter forecast presentation implemented. New device suite pending; live projection and shared publication remain gated. |
| Q3 resource profiling and optimization | U03/R01 | Measurement harness implemented | Frozen fork vs exact candidate on one emulator, same fixture and three repetitions. Actual results pending. |
| Q4 QA and handback | R01 | Not started | Freeze SHA, exact evidence, integration requests and unresolved gates |

## Scope and integration

See the exact allowlist in the handover and the branch-only scope workflow. Scope success is not a safety or functional test. Record necessary protected-file changes in docs/product-quality/INTEGRATION_REQUESTS.md without applying them. All physical switching, releases, deployment, paid services, shared integration and real-device commissioning remain prohibited without separate approval.

## Commit evidence

Append each package with its SHA, changed files, test names/counts, exact CI URL/conclusion, artifacts inspected, measurement limitations, open issues and next work. Do not overwrite earlier evidence or claim pending work passed.

## Ownership clarification

The owner has ended Claude's participation. Only two ChatGPT threads are active. The lead owns `chatgpt/product-features` and `chatgpt/shared-architecture`; the latter inherits Claude's frozen checkpoint. Quality remains on `chatgpt/product-quality` with exactly the same file allowlist, priorities, and fork point. The lead owns integration, architecture, and audit; the quality thread must not edit them. Initial quality scope run 48215586964 passed.

### Q0 initial evidence

See [baseline review](product-quality/BASELINE_REVIEW.md) for exact inherited SHA, CI IDs, verified artifact digest, visible defects and setup limitation. Added `.github/workflows/product-quality-device.yml` (read-only, branch-scoped). No Android build/device execution for this new commit claimed yet. Next: fix adaptive evidence layout and add compact large-font regression, retaining all 13 assertions/suites.

### Q1 increment 1 — responsive evidence and large text

- Verified Q0 parent 6fc55c33d74cea1e024e7a52785bd36056de5ab2; scope run 48216410383 passed. Initial exact quality head 875feb950fd38656fd2924ab8fa4f56a39047510 APK run 48215586943 passed. Q0 build 48216410363 and device run 48216410499 were still running at inspection. No new passing device result claimed.
- Reread updated handover: two active ChatGPT threads, lead owns product and architecture. Scope unchanged; prior commits preserved.
- Components.kt: RowItem chooses stacked vs two-column presentation using actual available width and font scale. All labels, values, qualifiers, callback and 48 dp minimum remain. Evidence occupies complete row width; no truncation. SegmentedTabs now exposes selectable-group and selected-tab semantics; same selection callback and scrolling.
- HomeDashboardCards.kt: responsive large-text static reading list when the available width cannot support two readable columns. Normal two-by-two energy diagram retained; static vs moving path description follows the actual motion state. No data/gate/model/intent/handler changes. Unknown remains unknown; true 0 W remains a reading.
- AdaptiveQualityUiTest (four cases): compact 320 dp/2x evidence layout and click; wide normal text side-by-side; night/partial Home true zero vs missing, battery navigation and reading details at 2x; 360 dp/1.5x selected scrollable tabs. Six actual emulator captures planned. Existing 13 test cases and assertions untouched. New suite explicitly executed and capture count checked by quality workflow; separate runner directories prevent mixed suite artifacts. All device/build checks for this increment pending; not TalkBack verification. Existing baseline duplicate screenshot framing remains an open item.
- Next: verify CI, inspect screenshots, extend refinements to finance/history and remaining cards, research official tariff schedules. No performance numbers claimed.

### Q2 increment 1 — official tariff source and bounded base-charge model

- Q1 commit 0bf7dbe887e06021047ab49ec0f4b7114943e9b5 scope run 48216758918 passed; APK 48216759019 running and device 48216758892 pending when checked. Q0 APK 48216410363 had passed server/unit steps; debug/lint/release still pending. Q0 device 48216410499 compiled both APKs and entered emulator step; tests not yet confirmed.
- Added [IESCO_TARIFF_EVIDENCE.md](product-quality/IESCO_TARIFF_EVIDENCE.md) with official links, notification/effective date, bounded CY2026 support, known rates/slab rules, incomplete eligibility/rounding/levy evidence and explicit assumptions. PDF screenshot tool could not render official files; official IESCO HTML rates and notification text agree. No private records.
- Added core/finance/DomesticTariffEngine.kt: immutable-by-use catalog, schedule overlap validation, regular reading-window gate, explicit conditional A-1(a) class and supply assumptions, exact decimal energy/fixed/minimum calculations, bounded usage, unknown fixed charges/unsupported cases, mandatory unmodelled-component list. No class inference or whole-house allocation; no all-in payable quote or UI connection yet.
- Added nine JVM regression cases in finance/DomesticTariffEngineTest.kt: 169/170/199/200/201, lifeline/previous-slab/whole-band, zero, missing sanctioned load, decimal and overflow bounds, invalid connection, unsupported/abnormal/cross-version dates, catalog overlap/gaps. New tests await actual execution; no green result claimed.
- Next: verify Q0/Q1 and finance CI; improve evidence history, qualification/range contracts and read-only UI. Do not bypass current authority or schema/host ownership for actual projections.

### Q0/Q1/Q2 exact-head verification and Q1 visual follow-up

- Q0 6fc55c33d74cea1e024e7a52785bd36056de5ab2: APK run 48216410363, scope 48216410383, device 48216410499 passed. Device log job 148005272609 reports 4 planning + 4 Home + 5 evidence cases, then 33 full instrumentation cases (OCR, migrations and link regressions included). Baseline device artifact 16243538005 identified.
- Q1 0bf7dbe887e06021047ab49ec0f4b7114943e9b5: APK 48216759019, scope 48216758918, device 48216758892 passed. Downloaded artifact 16244611039; SHA-256 verified 7a7d3f8a12e19ad5197b5cb29155f1ec4bd1a4b0c081d8d49189ca91c69bba30. Pixel 6 profile API 34, 1080x2400, density 420. Actual logs: planning 4/4, Home 4/4, evidence 5/5, AdaptiveQualityUiTest 4/4, full suite 37/37 (includes OCR, link, upgrade, load). Inspected all 25 PNGs in five contact sheets: 22 unique (3 duplicate pairs, including adaptive evidence/bill capture). Stacked evidence values/readable qualifiers and large-font Home unknown/true-zero states visibly improved. **New issue:** selected-tab capture at 1.5x visibly clips Overview/Forecast despite selected semantics passing. Fix unbounded natural tab widths, preserve callback/semantics, strengthen existing test using actual GetTextLayoutResult.hasVisualOverflow. No TalkBack or complete visual acceptance claim. Duplicate root captures remain outstanding.
- Q2 f683fff3c88c935dc8e0e1647ad041b4d176e8a9: APK 48217300440, scope 48217300446 passed. Downloaded verification artifact 16243882245; SHA-256 verified 742b2626ea7844ae8354c49f6e710058aa304ec4c3448094fab0f76d8c100d7d. Parsed all 63 JUnit XML files: 486 tests, 0 failed, 0 errors, 0 skipped; DomesticTariffEngineTest 9/9. Device run 48217300380 still running at inspection.

### Q2 increment 2 — single-meter conditional bill projection

- MeterBillForecast.kt accepts only a confirmed active physical meter, identity-bound fresh ledger evidence, complete billing usage with zero unassigned uncertainty, qualified good-quality outlook, independently confirmed ordinary billing window matching the existing billing projection, and explicit tariff supply/class assumption. Never takes calendar use as billed usage or assigns the same whole-house future use to both meters. Validates days remaining, observed use, ordered bounded range; calculates low/typical/high separately using the versioned tariff engine. If any scenario crosses the assumed class limit or unsupported tariff interval, the entire range is unavailable; does not silently substitute a cheaper/more expensive category. No physical or data effects.
- MeterBillForecastTest: nine new JVM cases covering actual billing vs calendar, meter separation and source identity, stale/future/preselection observation, unknown usage, sparse/stale forecasts, period mismatch, range bounds, protected threshold crossing and unknown fixed charge. New build/tests pending.
- Q1 tab fix and stronger layout assertion included as an evidence-driven follow-up. No protected files changed. Next: actual bill history presentation and typed read-only forecast card, integration contract for missing confirmed source/window/connection evidence, and reproducible Android profiling.

### Q2 increment 3 — confirmed bill history and read-only financial presentation

- Parent 00353814f182f1b3c47be024b8c1fc9d78c32d65 scope 48219003247 passed; APK 48219003223 running and device 48219003245 pending when inspected. Strengthened the new projection contract with explicit outlookGeneratedAt bound to the fresh observation, including future/pre-observation/missing issuance regression.
- BillFinancialHistory.kt: bounded latest-revision-per-reading review (max six displayed; no sum of duplicate revisions or unverified account totals); preserves negative credit, measured zero, unknown optional charges; refuses wrong meter, invalid/future records and conflicting revisions. Six-prior-month evidence helper requires explicit confirmed billing months, ordinary treatment, identical account epoch, valid consecutive dates and revision evidence. Reports only historical <=200 kWh evidence, never legal eligibility. Historical base reconciliation requires matching confirmed physical reading dates/account continuity/category/connection, preserves actual bill and unknown components; actual minus modeled base is NOT a billing error. Fixed reference examples at 170/200/201 kWh use explicit assumed classifications and energy charges only.
- BillHistoryScreen inserts BillFinanceOverview from its existing history flow, gated by ProductAnalysis.allowed() AND existing BillIdentityRepository.standalone(); no new DB query/worker/vendor request. Actual latest bill uses PKR and kWh, recorded components and dates expandable. No editor/scan/save/identity changes (BillEditor onward unchanged). Linked devices see shared-pending instead of new local computations. Production forecast remains unavailable until the lead provides confirmed source-bound tariff/billing inputs; reference examples expressly not forecasts. Standalone projection UI implemented/tested with synthetic available and unavailable inputs, separate from actual amounts and with exclusions/conditional allocation visible.
- BillFinancialHistoryTest adds 8 JVM cases, BillFinanceUiTest adds 3 actual Android instrumentation cases and four captures; dedicated quality workflow explicitly runs them and verifies count. No new tests claimed passing yet. Integration contract recorded in [INTEGRATION_REQUESTS.md](product-quality/INTEGRATION_REQUESTS.md). No protected files touched; no actual all-in price, protected status, TalkBack or real shared acceptance claim.

### Q3 increment 1 — comparative performance measurement harness

- Verified Q2 overview commit 9d064e09c5c643a64b8b1d754c70359c51e5a9f6: scope 48219296627 passed; APK 48219296724 and device 48219296638 not yet complete at last inspection. Parent 00353814f182f1b3c47be024b8c1fc9d78c32d65 server/JVM steps passed in 48219003223 (debug/lint/release remaining when checked). Earlier f683fff3 device 48217300380 passed. New projection/history device evidence still pending.
- New profile fixture and scripts in docs/product-quality/profile/; [measurement protocol](product-quality/profile/README.md). Added deliberate [profile]-triggered comparative-profile job to existing owned device workflow. Exact frozen fork and candidate compiled in temporary detached worktrees with identical synthetic test; baseline and candidate use same disposable emulator, no credentials or network. Three repeats actual demo launch and instrumented Home/30/60-day scroll interactions, idle/active CPU, memory and frame evidence. Raw outputs and summary artifact only; no performance optimization or result claimed yet. No protected paths or branch edits.

### Q1/Q2 follow-up — exact test evidence and corrective UI/CI work

- 00353814 APK 48219003223 passed, scope 48219003247 passed, device 48219003245 failed (job 148014288004): planning 4/4, Home 4/4, evidence 5/5, adaptive 3/4; enlargedScrollableTabsExposeTheirSelectedState caught actual TextLayoutResult visual overflow for Overview. No test assertion removed; natural width change was insufficient. Finance was not part of that SHA. 9d064e09 APK 48219296724 and scope 48219296627 passed; its queued device run 48219296638 cancelled when superseded. 49c6d7f6 APK 48219613213 and scope 48219613210 passed. Downloaded exact-head verification artifact 16244833869: SHA-256 verified 2937badc67b62fb184858dcfc29b3f7608773507615442d3fa1dc5315f166414; parsed 65 JUnit XMLs: 503 tests, 0 failures/errors/skipped, including 9 tariff + 9 projection + 8 historical finance tests. No device result assumed for the new finance UI. 49c6d7f6 device/profiling run 48219613230 was in progress; both jobs compiled their APKs and started emulator.
- Corrected SegmentedTabs using the same explicit text style for measuring and drawing; allocate stable measured width/height for both weights plus 4 dp slack and 48 dp minimum, horizontally scroll overflow. Retains selected state/callback. Preserve actual TextLayoutResult overflow assertion, enhance failure diagnostics and capture before assertion. No passing result until rerun.
- Replaced fail-fast inline CI suite sequence with run_device_suites.sh: execute all five focused suites and full 40-case regression even if a focused suite fails; strict expected test and capture counts, exact log evidence, per-suite results TSV, fail overall if any suite fails. Runs disposable emulator only and preserves screenshots even on assertion failure. No test skipped or weakened. New CI pending.
