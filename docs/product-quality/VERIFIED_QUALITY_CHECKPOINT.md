# Product quality — verified independent application checkpoint

Date: 9 December 2026. Exact application code SHA: `1bc0f62ac83ff4c36f96fa577627f19966e5bee5`. Branch chatgpt/product-quality, frozen fork `2412575346a1897a9f9842379de3858af31153f3`, 19 commits ahead, zero behind. Scope checks passed. This is a passing independent candidate, not a release, integrated product or electrical commissioning approval.

## Actual CI and artifact evidence

| Exact-head run | Result | Artifact / checks |
|---|---|---|
| [Build APK 48223305861](https://github.com/nisar87/Inverter_Management/actions/runs/48223305861) | PASS | Debug/lint/release CI build and unit tests |
| [Device 48223305798](https://github.com/nisar87/Inverter_Management/actions/runs/48223305798) | PASS | Job 148032014710; actual full instrumentation 50/50 plus focused suites |
| [Scope 48223306021](https://github.com/nisar87/Inverter_Management/actions/runs/48223306021) | PASS | Frozen-base allowlist |

Downloaded [JVM artifact 16245903839](https://github.com/nisar87/Inverter_Management/actions/runs/48223305861/artifacts/16245903839), 93,158 bytes, SHA256 877ae2dab44469d166507a5c659ec7c7a913957c4fb53f7030da77814c1d43fa verified. Parsed all 66 JUnit XML files: **507 tests, 0 failures, 0 errors, 0 skips**, including DomesticTariffEngineTest 9, MeterBillForecastTest 10, BillFinancialHistoryTest 8, PaletteContrastTest 3. Scope pass not a safety test. Standard CI release build artifact is internal only, not a published release.

Downloaded [device artifact 16247791263](https://github.com/nisar87/Inverter_Management/actions/runs/48223305798/artifacts/16247791263), 5,256,358 bytes, SHA256 3d9797b410d88ba6778dde61425d968f5c01502286d7d516fa89de583d979e28 verified. device-profile.txt confirms exact SHA, API34, 1080x2400, density420. Parsed suite-results.tsv and actual OK counts.

| Suite | Actual passed | Captures |
|---|---:|---:|
| Planning | 5/5 | 8/8 |
| Home | 4/4 | 7/7 |
| Evidence | 5/5 | 6/6 |
| Adaptive | 4/4 | 6/6 |
| Finance | 3/3 | 4/4 |
| Extended | 5/5 | 5/5 |
| Historical | 4/4 | 4/4 |
| Full instrumentation | 50/50 | — |

All 40 PNGs byte-distinct (37 root 1080x2209; 3 card/row crops 628x416, 974x750, 974x1305). Inspected every capture in seven contact sheets. Original captures retained in CI artifact. Actual 2x row test passed; full-width evidence legible, tab labels fully visible, selected styling consistent. Forecast legends stack at compact 2x, use distinct fill/outline, correct axes; no missing-data forecast fabricated. Home actual/partial/stale/demo labels, true-zero vs unknown and inverter-grid distinction visible; physical meter scenario and allowance evidence retained. Maintenance before/after date rows now separate and legible; noncausal qualifier retained. Battery inconsistency and cycle evidence, report complete/partial/unknown, synthetic crop boundary and 10% trim, historical trend complete/partial/zero/unavailable markers, forecast accuracy range and hypothetical replay captured. Financial synthetic actual vs conditional costs, signed/zero/unknown adjustments, dates, assumed class, source and shared-pending state captured; no live owner bill. Large 2x layouts remain vertically long (scrollable by design); no promise of complete accessibility or all protected-host states.

## Scope and integration readiness

Read-only comparison at inspection: product lead 2cc9d579e353d504f1e32e6c2d3629defe1ded04, architecture lead dc3756940d48dd58765fa38e894158b112e2ef44. Their independent deltas (9 and 65 paths from respective bases) do not intersect the 45-path verified quality delta below. This is a file overlap check only; no merge or combined test performed. Lead owns branch reconciliation after approval.

| Change | Path |
|---|---|
| added | `.github/workflows/product-quality-device.yml` |
| added | `.github/workflows/product-quality-scope.yml` |
| modified | `app/src/androidTest/java/pk/nisar/solarmaster/HomeDashboardUiTest.kt` |
| modified | `app/src/androidTest/java/pk/nisar/solarmaster/ProductPlanningUiTest.kt` |
| added | `app/src/androidTest/java/pk/nisar/solarmaster/quality/AdaptiveQualityUiTest.kt` |
| added | `app/src/androidTest/java/pk/nisar/solarmaster/quality/BillFinanceUiTest.kt` |
| added | `app/src/androidTest/java/pk/nisar/solarmaster/quality/EvidenceAndPhotoUiTest.kt` |
| added | `app/src/androidTest/java/pk/nisar/solarmaster/quality/HistoricalEvidenceUiTest.kt` |
| added | `app/src/main/java/pk/nisar/solarmaster/core/finance/BillFinancialHistory.kt` |
| added | `app/src/main/java/pk/nisar/solarmaster/core/finance/DomesticTariffEngine.kt` |
| added | `app/src/main/java/pk/nisar/solarmaster/core/finance/MeterBillForecast.kt` |
| modified | `app/src/main/java/pk/nisar/solarmaster/ui/BatteryCycleCard.kt` |
| modified | `app/src/main/java/pk/nisar/solarmaster/ui/BillHistoryScreen.kt` |
| modified | `app/src/main/java/pk/nisar/solarmaster/ui/BillPhotoReview.kt` |
| modified | `app/src/main/java/pk/nisar/solarmaster/ui/Components.kt` |
| modified | `app/src/main/java/pk/nisar/solarmaster/ui/DemandPlanningCard.kt` |
| modified | `app/src/main/java/pk/nisar/solarmaster/ui/HistoricalPerformanceCards.kt` |
| modified | `app/src/main/java/pk/nisar/solarmaster/ui/HistoricalReplayCard.kt` |
| modified | `app/src/main/java/pk/nisar/solarmaster/ui/HomeDashboardCards.kt` |
| modified | `app/src/main/java/pk/nisar/solarmaster/ui/MaintenanceOutcomeCard.kt` |
| modified | `app/src/main/java/pk/nisar/solarmaster/ui/PeriodicHealthReportHistory.kt` |
| modified | `app/src/main/java/pk/nisar/solarmaster/ui/SolarPlanningCard.kt` |
| modified | `app/src/main/java/pk/nisar/solarmaster/ui/SunsetAuditCard.kt` |
| added | `app/src/main/java/pk/nisar/solarmaster/ui/quality/BillFinanceOverview.kt` |
| added | `app/src/main/java/pk/nisar/solarmaster/ui/quality/EvidenceDisclosure.kt` |
| added | `app/src/main/java/pk/nisar/solarmaster/ui/quality/MeasuredEnergyTrend.kt` |
| added | `app/src/main/java/pk/nisar/solarmaster/ui/quality/PlanningChartPresentation.kt` |
| added | `app/src/test/java/pk/nisar/solarmaster/finance/BillFinancialHistoryTest.kt` |
| added | `app/src/test/java/pk/nisar/solarmaster/finance/DomesticTariffEngineTest.kt` |
| added | `app/src/test/java/pk/nisar/solarmaster/finance/MeterBillForecastTest.kt` |
| added | `app/src/test/java/pk/nisar/solarmaster/quality/PaletteContrastTest.kt` |
| added | `docs/PRODUCT_QUALITY_HANDOVER.md` |
| added | `docs/PRODUCT_QUALITY_PROGRESS.md` |
| added | `docs/product-quality/BASELINE_REVIEW.md` |
| added | `docs/product-quality/CONTRAST_REVIEW.md` |
| added | `docs/product-quality/IESCO_TARIFF_EVIDENCE.md` |
| added | `docs/product-quality/INTEGRATION_REQUESTS.md` |
| added | `docs/product-quality/VERIFIED_UI_REVIEW_3CCBE6C.md` |
| added | `docs/product-quality/VERIFIED_UI_REVIEW_FB76943.md` |
| added | `docs/product-quality/profile/FIRST_PROFILE.md` |
| added | `docs/product-quality/profile/QualityProfileFixtureTest.kt` |
| added | `docs/product-quality/profile/README.md` |
| added | `docs/product-quality/profile/run_profile.sh` |
| added | `docs/product-quality/profile/summarize_profile.py` |
| added | `docs/product-quality/run_device_suites.sh` |

The handover/scope-check files were lead setup files, unchanged by quality after initial ownership clarification. This verification/profile marker changes only quality-owned docs and CI scripts/workflow, no application or test sources.

## Open gates / decision

- Q1 component-level device and visual acceptance achieved; actual TalkBack, full protected hosts (manual/hold/trip/fault/budget/pending readback/navigation), actual combined role behavior and owner aesthetic review remain.
- Q2 verified base/energy charges and typed conditional range; live input and authoritative shared snapshot integration blocked until owner-reviewed private proof, actual BillIdentity callback, source/window/rate terms, publication expiry and fencing supplied by lead. No exact all-in payable forecast, utility eligibility claim, or future rate assumption. Unknown levies remain unknown. See [integration requests](INTEGRATION_REQUESTS.md) and [tariff evidence](IESCO_TARIFF_EVIDENCE.md).
- Q3 two comparative runs, custom layout withdrawn after strict text regression. Final same-fixture baseline versus verified code comparison initiated with reversed order; no result yet. See [first profile](profile/FIRST_PROFILE.md), [second profile](profile/SECOND_PROFILE.md). Real-phone performance/battery, backend queries, all rendering paths remain separate.
- Q4 freeze this application code as independent candidate, not integrated acceptance. Final profile evidence and lead combined exact-commit tests required. No physical actuation, deployment, release, paid-service use or protected edits.

Do not restart or discard any completed work. No merge to another branch. The lead must own final combined acceptance.

## Repeat exact-source verification and closeout follow-up

Checkpoint 095c02ba7a3fb26f4b5a598b9f8856351fe83699 changed only owned docs/CI relative to the application pin. [APK 48318652367](https://github.com/nisar87/Inverter_Management/actions/runs/48318652367) and [scope 48318652375](https://github.com/nisar87/Inverter_Management/actions/runs/48318652375) passed. [Device job 148354857980](https://github.com/nisar87/Inverter_Management/actions/runs/48318652366/job/148354857980) passed all focused suites and the full 50-case suite. Downloaded [JVM artifact 16294525046](https://github.com/nisar87/Inverter_Management/actions/runs/48318652367/artifacts/16294525046), 92,982 bytes, SHA256 aff1d0143c14604eb1764976579b62defd648e764d931728ab9605e1c3287455 verified; 66 XMLs, 507/507, zero failure/error/skip, including 27 finance and 3 contrast. Downloaded [device artifact 16292078409](https://github.com/nisar87/Inverter_Management/actions/runs/48318652366/artifacts/16292078409), 5,256,194 bytes, SHA256 43dfaebd2551c031b8e6776dd1fb4fdd47dbdfa24885e5eb5da4edd4356c268b verified, all expected 40 PNGs present and byte-distinct. Exact SHA in device-profile; 7 focused suites + full PASS. The earlier 40-image visual review applies to byte-identical app/test sources, not a new visual inspection of repeat captures.

The separate final comparative job [148354857394](https://github.com/nisar87/Inverter_Management/actions/runs/48318652366/job/148354857394) failed at emulator script parsing (multiline if split into separate commands), after both builds passed. No valid final profile measurements. Corrective commit uses one Bash entry point and six host-only tests, verified locally; actual retry pending. Prior two measurement reports remain valid only for their exact compared SHAs. No app changes or unverified performance claims.

Read-only overlap check repeated against lead product 2cc9d579e353d504f1e32e6c2d3629defe1ded04 and architecture dc3756940d48dd58765fa38e894158b112e2ef44: 47 checkpoint paths, zero intersections. The lead may integrate the independently green application code pin 1bc0f62 after owner approval; include latest quality docs/CI corrections separately. Do not treat a successful integration as established until the lead runs combined tests. Independent application implementation, regression verification and visual review are complete at the code pin. Final profiling retry and actual TalkBack/owner/combined finance and shared-authority acceptance remain explicit gates; no claim of 100% overall readiness.

## Final performance evidence and post-checkpoint independent audit

Final reversed-order profiling succeeded at exact 8cb941d2, [job 148417045252](https://github.com/nisar87/Inverter_Management/actions/runs/48335980658/job/148417045252), artifact 16300882754, verified hash and raw records: [FINAL_PROFILE.md](profile/FINAL_PROFILE.md). Reverse-order result does not support a causal startup improvement. All 40 repeat screenshots compared, 36 byte-identical, remaining four visually reviewed without new visible issue. 8cb941d2 APK and scope passed; previous full 50-case device evidence preserved. Separate finance audit corrections at 68e5273fb7e6b75f19b95d1ff057887e4efe3df0 require their new 509-JVM and 51-device suites; exact scope passed, latest build/device status failure / in_progress at this documentation checkpoint. The newer source pin supersedes this earlier application pin only after verification. See [FINAL_INDEPENDENT_AUDIT.md](FINAL_INDEPENDENT_AUDIT.md). No integrated or physical acceptance claim.

## Final tested code pin — supersedes earlier checkpoints

Exact fully verified independent code pin: `1e1bad79f3d0d1b496b6d03e717dde4d8ba32e54`. [APK/build 48338051346](https://github.com/nisar87/Inverter_Management/actions/runs/48338051346) passed server tests, JVM tests, debug/lint and signed internal APK build; publishing step skipped. [Ownership 48338051390](https://github.com/nisar87/Inverter_Management/actions/runs/48338051390) passed. [Device 48338051306](https://github.com/nisar87/Inverter_Management/actions/runs/48338051306), job 148429191076, passed all seven focused suites and full 51/51. Downloaded JVM artifact [16301789146](https://github.com/nisar87/Inverter_Management/actions/runs/48338051346/artifacts/16301789146) (93,018 bytes, SHA-256 `0a9d1465945543e73de2f1ab2d457e91811f8c86b58cb0633dfe404806830c72`), validated ZIP and parsed 66 TEST XMLs: 509 tests, 0 failures, 0 errors, 0 skips; 29 finance (10 history, 9 tariff, 10 projection) and 3 contrast. Downloaded device artifact [16303177241](https://github.com/nisar87/Inverter_Management/actions/runs/48338051306/artifacts/16303177241) (5,422,582 bytes, SHA-256 `59a1ce3034736a29b8dfc321ee6871f42d46fff84219dbc8a53b920f1863199e`), validated ZIP, matched exact SHA in device-profile, actual suite-results.tsv and full instrumentation log (OK (51 tests), 92.365 s). 41/41 distinct PNGs: all 40 prior visually reviewed captures byte-identical to 16247791263, and all 41 identical to preceding audit artifact 16300864113. Inspected new historical comparison capture at 320dp/2x; actual PKR 3,000.00, energy PKR 1,964.70, fixed PKR 450.00, modeled base PKR 2,414.70, difference PKR 585.30 and not-a-billing-discrepancy caveat readable. Screenshot is a scrolled viewport, not a whole-card capture. Test confirms corrected revision does not display stale comparison. No real bill/account used. Earlier 68e5273 APK 48337407580 failed on Maven HTTP 429 before JVM execution, not an assertion; source-identical 1e1bad79 successful retry resolves that infrastructure failure. Earlier 68e5273 device 48337407695 also passed 51/51. 8cb941d2 complete device/profile workflow 48335980658 and APK 48335980421 passed. No pending independent code/test defect identified.

This is the final independent application candidate. The concluding Markdown-only handover commit does not change its app, tests or CI. Use [FINAL_HANDOVER.md](FINAL_HANDOVER.md) for closure and current lead gates rather than earlier pending-state records.
