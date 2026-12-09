# Product quality — progress ledger

Owner: new ChatGPT thread. Branch: `chatgpt/product-quality`. Frozen fork point: `2412575346a1897a9f9842379de3858af31153f3`.

Read [PRODUCT_QUALITY_HANDOVER.md](PRODUCT_QUALITY_HANDOVER.md) before writing code. No other branch or global tracker edits.

| Package | Requirements | State | Evidence / remaining |
|---|---|---|---|
| Q0 baseline and CI | U03/R01 | In progress | 13 inherited device tests passed; 19 PNGs inspected (17 unique), artifact hash verified. New branch-only reproduction pending. See [baseline review](product-quality/BASELINE_REVIEW.md). |
| Q1 premium UI and accessibility | U01/U02/U03 | Not started | Existing visual leaves only; actual before/after and interactive tests |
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
