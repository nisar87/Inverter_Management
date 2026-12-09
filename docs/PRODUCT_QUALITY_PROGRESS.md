# Product quality — progress ledger

Owner: new ChatGPT thread. Branch: `chatgpt/product-quality`. Frozen fork point: `2412575346a1897a9f9842379de3858af31153f3`.

Read [PRODUCT_QUALITY_HANDOVER.md](PRODUCT_QUALITY_HANDOVER.md) before writing code. No other branch or global tracker edits.

| Package | Requirements | State | Evidence / remaining |
|---|---|---|---|
| Q0 baseline and CI | U03/R01 | In progress | 13 inherited device tests passed; 19 PNGs inspected (17 unique), artifact hash verified. New branch-only reproduction pending. See [baseline review](product-quality/BASELINE_REVIEW.md). |
| Q1 premium UI and accessibility | U01/U02/U03 | Implementation in progress | Responsive evidence rows, accessible selected tabs and large-text Home layout added; four new device tests pending execution. |
| Q2 IESCO financial intelligence | M03/M04 | Not started | Verified effective tariff sources, pure finance tests, read-only card |
| Q3 resource profiling and optimization | U03/R01 | Not started | Measured comparable Android runs; real-phone battery measurements separate |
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
