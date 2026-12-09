# Verified UI review — 3ccbe6c (9 December 2026)

Exact SHA: 3ccbe6c878909bdfc9067d373d354dd43968edb6. Build 48220766685 and scope 48220766539 passed; [device run 48220766637](https://github.com/nisar87/Inverter_Management/actions/runs/48220766637), job 148020155520 passed. Downloaded [artifact 16246136452](https://github.com/nisar87/Inverter_Management/actions/runs/48220766637/artifacts/16246136452), 3,884,842 bytes, independently verified SHA-256 9c61ae8474133acfae21190f3220a7a398f175321083c9ea9375bce31feb8a44. device-profile.txt confirms exact SHA, Android API34 1080x2400 density420.

| Suite | Actual tests | Actual PNGs | Result |
|---|---:|---:|---|
| Planning | 4 | 6 | PASS |
| Home | 4 | 7 | PASS |
| Evidence | 5 | 6 | PASS |
| Adaptive | 4 | 6 | PASS |
| Finance | 3 | 4 | PASS |
| Full instrumentation | 40 | not counted | PASS |

Checked exact OK lines from runner logs and suite-results.tsv. These are synthetic emulator results, not live installation or TalkBack acceptance.

All 29 PNGs (1080x2209) reviewed in six actual contact sheets; 26 unique, 3 duplicate pairs (adaptive-bill-row/adaptive-evidence, home-energy/home-meters, demand-light/forecast-light). The later chart/capture commit intentionally uses card-scoped captures for these; its results remain pending. Contact sheets are local review artifacts; original captures are retained by CI.

Observations:
- Selected Overview/Forecast/History labels now visibly complete at 360dp/1.5x; selected styling and actual text overflow assertion pass. Previous residual clipping is resolved on this exact SHA.
- 320dp/2x evidence stack remains legible, preserves labels/value/qualifier and confirmed bill action. Partial Home distinguishes true zero (solar 0 W), missing inverter grid, and measured DC; details retain inverter-reported 78% caveat.
- Light Home energy scene, meter allowances, plan-ahead and dark demo are consistent in these fixtures. Stale screen does not show old power as current. Full real protected host states, manual controls and multi-phone acceptance remain open.
- First actual financial captures: confirmed PKR 3,000.00 vs conditional typical base PKR 2,414.70, range PKR 2,401.69–2,791.99, energy PKR 1,964.70, fixed PKR 450, dates/assumed category/coverage and exclusions visible. Dark 2x screenshot visibly retains negative FPA -15.00, unknown taxes and zero fees. Hypothetical reference examples labeled energy only. Shared-pending hides local amounts. These are synthetic inputs, not a live forecast or actual owner bill.
- Compact installation review and sunset evidence are readable, although necessarily long at increased scale. Earlier chart still uses color-only distinctions; subsequent chart commit addresses these (not yet verified). No new layout flaw requiring a rollback at this SHA.

Latest observed status at review: 1e8882a6 build 48221004576 passed, device/profile 48221004637 in progress. fb769435 scope 48221672459 passed, unit stage of build 48221672463 passed (debug/lint still in progress), device 48221672466 in progress. d4cb7df8 and 09822462 had failed compilation before the receiver-shadowing correction; these remain failures, not retroactively green.
