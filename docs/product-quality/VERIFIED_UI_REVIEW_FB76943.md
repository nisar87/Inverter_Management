# Verified screenshot review — fb769435

Exact commit fb7694353749bc60c9df8cfcd5c2a9f1b9e5293b. APK run 48221672463 passed; scope 48221672459 passed. [Device run 48221672466](https://github.com/nisar87/Inverter_Management/actions/runs/48221672466), job 148024013457 failed the actual 2x evidence-row text overflow assertion (both focused and full run). Full 45/46; all other focused cases passed. No green claim for that device run. Downloaded [artifact 16247025302](https://github.com/nisar87/Inverter_Management/actions/runs/48221672466/artifacts/16247025302), 4,325,171 bytes; independently calculated SHA-256 d07024f2173e91d3b6b948060ea2deffba957db3890a6b1be6942d1c6d775dab, matching provider digest. Inspected every captured PNG in six local contact sheets. 34/34 PNGs byte-distinct; 32 full-root 1080x2209, two card crops 974x750 and 974x1385. Adaptive only 4/6 expected captures because the compact-row assertion failed before capture. Unique captures do not imply complete suite.

| Suite | Executed | Captures | Status |
|---|---:|---:|---|
| Planning | 5/5 | 8/8 | PASS |
| Home | 4/4 | 7/7 | PASS |
| Evidence | 5/5 | 6/6 | PASS |
| Adaptive | 3/4 | 4/6 | FAIL |
| Finance | 3/3 | 4/4 | PASS |
| Extended | 5/5 | 5/5 | PASS |
| Full | 45/46 | — | FAIL |

Visual review: filled/outlined bars distinguish the two forecast series, time axes show 00:00 / 12:00 / 24:00 at 2x with no visible clipping, and distinct demand/meter card captures correct the previous duplicate evidence problem. However, side-by-side legend labels still split words at 320dp/2x (Demand, Solar scenario, Higher-radiation window, Other forecast hours) and at some 1.3x widths. Measure actual label widths and stack legend items when they cannot fit. Maintenance period text joins two ISO dates without whitespace and breaks through digits at 2x; display separate before/after rows with spaced separators. Both changes retain all typed inputs, callbacks and exact date evidence. Existing strict axis and accessibility assertions retained; add compact stacked-position checks to existing planning test.

Extended screens: synthetic crop shows original image boundary and explicit 10% left trim; negative/zero/unknown finance components retained; battery inconsistency, partial/zero/unavailable report coverage and noncausal maintenance qualifiers remain visible. No actual bill/photo, real switching or linked-device acceptance. No blanket TalkBack claim. Visual review at this SHA cannot verify later history, palette or corrective row changes.

Current pending gates: exact-head build, complete 50-case instrumentation, historical chart captures, new contrast tests, row correction and additional performance result. No features added beyond resolving reviewed defects.
