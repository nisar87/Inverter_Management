# Q3 final reversed-order Android comparison — verified

Run [48335980658, comparative-profile job 148417045252](https://github.com/nisar87/Inverter_Management/actions/runs/48335980658/job/148417045252) succeeded. Downloaded [artifact 16300882754](https://github.com/nisar87/Inverter_Management/actions/runs/48335980658/artifacts/16300882754), 63,143 bytes, 48 entries; verified SHA-256 `0ac40a4983bc4d6a7c972a8da0f8927eea986302ee0f72a8fdb2a765c7c0ca2d`. Inspected SUMMARY.md, actual measurement-order.txt, device-profile.txt and both raw metrics.tsv. Candidate `8cb941d227c4dd4fc225fbdb28508e4bdaf11e95` (app and tests byte-identical to 1bc0f62) first, baseline `2412575346a1897a9f9842379de3858af31153f3` second. Three repetitions, same fixture and API34 Pixel 6 emulator 1080x2400 density420, same reduced-motion/system font settings, debug APKs and instrumentation. No live equipment/account/credentials.

| Median [min,max] | Baseline | Candidate |
|---|---:|---:|
| Cold TotalTime ms | 2497 [2373,2532] | 3386 [2597,3714] |
| HOT resume TotalTime ms (n=2) | 348 [283,413] | 328 [294,362] |
| Idle process CPU, one-core % | 0.0 [0.0,0.1] | 0.0 [0.0,0.2] |
| Idle PSS KiB | 120379 [119521,126866] | 120925 [120341,128583] |
| Active process CPU, one-core % | 87.4 [83.6,87.5] | 88.1 [83.4,90.1] |
| Active interaction ms | 2041 [2030,2228] | 2140 [2099,2398] |
| Active PSS KiB | 124703 [124361,127327] | 123153 [122279,123464] |
| Active private dirty KiB | 109276 [109196,111732] | 107700 [107136,107792] |
| Rendered frames | 33 [33,34] | 34 [33,34] |
| Legacy janky frames % | 91.2 [87.9,93.9] | 88.2 [87.9,94.1] |
| P95 frame time ms | 150 [150,200] | 150 [150,250] |

One resume per variant was reported UNKNOWN and lacked TotalTime; excluded from HOT data, kept raw. Raw idle CPU baseline 4/0/1 ms and candidate 5/0/0 ms; rounded median 0.0 does not establish no background usage. No device battery measurement.

**Interpretation:** Earlier forward-order comparisons suggested faster candidate startup; reversing order instead measures slower cold startup (median 3386 vs 2497 ms). Order/runner/cache/thermal effects materially confound comparisons; no causal startup improvement established. Candidate active PSS lower by 1550 KiB, idle PSS higher by 546 KiB. Active CPU and interaction duration slightly higher; P95 median unchanged and legacy jank high for both instrumented emulator workloads. No guaranteed speed, power or production smoothness gain. Keep proven readable UI, reject previously failed custom layout. Preserve exact raw evidence; do not remove safeguards or shorten polling for a metric. Physical phone and full real-screen/backend profiling remain lead/owner acceptance, not demonstrated by this fixture.

The later audit source commit `68e5273fb7e6b75f19b95d1ff057887e4efe3df0` changes finance validation and optional historical comparison UI only; it does not change the exercised Home, evidence rows, tabs or fixture. This measurement is for the exact candidate above, not the later full app or finance workload. No new performance optimization claim. Final independent comparative profiling delivered; earlier failure was corrected and this actual job succeeded.
