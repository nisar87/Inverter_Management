# Q3 second comparative Android measurement — verified artifact

Run [48221004637, profiling job 148023288201](https://github.com/nisar87/Inverter_Management/actions/runs/48221004637/job/148023288201) succeeded. Companion device job 148023288004 failed the actual 2x row overflow regression, so the overall workflow is not green. Downloaded artifact [16245718053](https://github.com/nisar87/Inverter_Management/actions/runs/48221004637/artifacts/16245718053), 92,203 bytes, 69 entries. Independently verified SHA256 6defce0756eb424fe6e2e72ae7fe26640f753f99f466d6f17a4caf40424638e9 and inspected its summary. Same emulator, same synthetic fixture, debug builds, three repetitions per variant, fixed order baseline/control/candidate. Raw logs retained.

| Median [min,max] | Original baseline | Immediate parent | Experimental optimization |
|---|---:|---:|---:|
| Cold TotalTime ms | 3599 [3347,4638] | 2401 [2369,2843] | 2397 [2332,2420] |
| HOT resume TotalTime ms | 327 [291,446] | 294 [267,373] | 282 [201,357] |
| Idle process CPU one-core % | 0.0 [0.0,0.1] | 0.1 [0.0,0.1] | 0.0 [0.0,0.0] |
| Idle PSS KiB | 119865 [118978,126009] | 120151 [119647,127414] | 119717 [119337,125412] |
| Active CPU one-core % | 85.2 [83.2,90.4] | 91.3 [90.6,92.0] | 87.4 [84.8,89.0] |
| Active cycle ms | 2411 [2354,2752] | 2459 [2288,2796] | 2362 [2231,2688] |
| Active PSS KiB | 124182 [123814,126237] | 122467 [121367,122607] | 123449 [123421,125469] |
| Active private dirty KiB | 109292 [109180,111232] | 107392 [106596,107440] | 108828 [108524,110420] |
| Rendered frames | 33 [32,33] | 33 [31,35] | 34 [30,36] |
| Legacy janky frames % | 93.9 [93.9,96.9] | 91.4 [87.9,96.8] | 91.7 [88.2,100.0] |
| P95 frame time ms | 200 [200,300] | 250 [200,250] | 200 [200,200] |

Exact baseline 2412575346a1897a9f9842379de3858af31153f3; immediate parent 3ccbe6c878909bdfc9067d373d354dd43968edb6; experimental 1e8882a640bc66537ade6b5bff4ea5248d0b6633. Experimental row measured lower active CPU/time than immediate parent, slightly higher active PSS; no causal or production benefit established. High instrumentation jank is not a physical-device estimate. Small sample, fixed ordering, runner/cache/thermal confound. Experimental custom layout rejected and withdrawn at d8240bdc for failing enlarged-text visual overflow assertion. Do not advertise the experimental results as current accepted code. Final profile will rerun original versus verified app source in reversed order; no app source change in marker commit. Real-phone battery, production timing, actual history queries and all chart paths remain unmeasured.
