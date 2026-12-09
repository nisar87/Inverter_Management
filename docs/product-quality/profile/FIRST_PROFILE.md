# Q3 — first comparative Android measurement (9 Dec 2026)

- [Workflow 48219613230, profiling job 148016612882](https://github.com/nisar87/Inverter_Management/actions/runs/48219613230/job/148016612882) succeeded. The separate visual device job 148016613273 failed; this is **not** a fully green workflow or an integrated acceptance result.
- Exact baseline 2412575346a1897a9f9842379de3858af31153f3; candidate 49c6d7f676434a5e926b7cf9e58efd48b401eb14; debug builds; identical fixture; API34 sdk_gphone64_x86_64, 1080x2400 density420, animator scale 0, system font scale1.0 (fixture 1.3). Same emulator, baseline then candidate. No real credentials, device or account. Both fixture runs succeeded.
- Downloaded artifact [16245024280](https://github.com/nisar87/Inverter_Management/actions/runs/48219613230/artifacts/16245024280), 63,140 bytes, 47 ZIP entries. SHA256 verified a9d9031329b3f8d0f949c06967d9c405f0a1211c32aacc779dc5e2a5a32c548e. Inspected SUMMARY.md, device-profile.txt and raw metrics.tsv for both variants. Raw meminfo/framestats and launch logs retained by CI; do not publish unsupported performance claims.

| Median [min,max], n=3 unless noted | Baseline | Candidate |
|---|---:|---:|
| Cold TotalTime, ms | 3446 [2758,3968] | 2400 [2372,2645] |
| HOT resume TotalTime, ms | 448.5 [238,659], n=2 | 441 [336,657] |
| Idle process CPU one-core %, rounded to 0.1 | 0.0 | 0.0 |
| Idle PSS, KiB | 119419 [118527,125941] | 119634 [119175,127292] |
| Active process CPU one-core % | 88.1 [83.1,91.1] | 88.7 [87.9,92.8] |
| Active cycle wall time, ms | 2519 [2264,2633] | 2460 [2299,2649] |
| Active PSS, KiB | 124295 [123495,126834] | 121878 [120880,122110] |
| Active private dirty, KiB | 109812 [109276,112224] | 107348 [106564,107428] |
| Rendered frames | 32 [32,34] | 34 [33,34] |
| Legacy gfxinfo janky frames % | 93.8 [88.2,96.9] | 88.2 [85.3,97.0] |
| P95 frame time, ms | 250 [150,250] | 250 [200,250] |

Raw idle CPU times were 0/1/1 ms baseline, 0/1/0 ms candidate, each 3000 ms; rounded 0.0% does not mean zero continuous/background work. One baseline resume was reported UNKNOWN with no TotalTime, wait 934 ms, not included in HOT numbers. No meaningful CPU improvement; active PSS lower on this candidate, idle PSS similar; startup lower but order/cache confounding. Large emulator debug/instrumentation jank flags motivate investigation, not real-phone percentages. No physical battery/power or production latency claims.

## Optimization chosen

RowItem is directly exercised dozens of times by the dense 30/60-day fixture and previously used a BoxWithConstraints subcomposition plus nested rows/columns for each item. Replace with a single custom measurement pass with finite width bounds, same compact breakpoint and full-width qualifiers, same click callback, logical text order, 48 dp target and adaptive measured heights. Values use consistent semibold emphasis; wide value blocks align to end, compact blocks align to start. No data, lifecycle, safety threshold, freshness, scheduler or repository change. No assumption that RowItem is the sole cause of jank. Strengthen existing compact layout test with actual text overflow checks. Use a new same-run immediate-parent control plus baseline and optimized head to measure whether changes help; no performance gain claimed for the new code before CI. 
