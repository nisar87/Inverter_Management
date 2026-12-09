# Final independent gap audit — 9 December 2026

Audited base of this increment: `8cb941d227c4dd4fc225fbdb28508e4bdaf11e95`, application pin 1bc0f62ac83ff4c36f96fa577627f19966e5bee5. Handover Q0–Q4 and requirements M03/M04/U01/U02/U03/R01 reviewed. This is an independent audit and corrective increment, not final integrated commissioning.

| Requirement | Verified independent evidence | Remaining or corrected gate |
|---|---|---|
| Q0 / R01 | 33 baseline cases, previous 50/50 complete device suites, signed-internal build and scope checks; actual artifacts retained | Repeat exact changed code CI before freeze |
| M03 / M04 | Versioned bounded domestic tariff, exact hundredths, confirmed bill history, source-bound one-slot baseline range; 27 prior finance JVM cases and 3 actual finance UI cases | Added explicit historical version requirement, 12-month consumption evidence and exact-revision reconciliation UI; new cases pending. Owner terms, latest bill/identity proof, weather-adjusted price inputs and shared publication are lead gates; no all-in cost or eligibility promise |
| U01/U02 | Responsive Home/planning, bill evidence, historical, battery, maintenance, camera crop, no color-only chart legend, 200% text | Earlier 40 distinct screenshots and tests verified; protected host control states, real linked views, physical camera/owner aesthetic and TalkBack require combined acceptance |
| U03 | 320/360/480 dp, multiple scales, reduced motion fixtures; palette arithmetic; two measured comparative runs and withdrawn failing optimization | Final reversed-order profile retry currently executing. Actual physical device power/latency, all real screen paths and TalkBack not established |
| R01 | Scope check green and clean ancestry; zero overlaps in preceding read-only lead comparison; no protected edits, release or actuation | Lead reconciles after owner approval, then repeats all combined tests, authority/transport/migration and real owner acceptance |

## Concrete gap corrections

- Historical reconciliation previously used the matching catalog interval without independently attested historical tariff version. Require version equality and reject unsupported period; never silently select another version.
- Six-month <=200 evidence did not include independent 12-month <=100 history evidence. Shared period qualification validates explicit months, meter, account generation, latest revisions, date continuity and missing/contradictory records. New typed evidence does not establish lifeline status. No actual classification inference.
- Forecast accepted qualifiedDays > existing LOOKBACK_DAYS. Enforce MIN_RELIABLE_DAYS..LOOKBACK_DAYS as upstream lead policy already does.
- Historical comparison previously pure-only. Add optional disclosure within finance card: actual amount, energy, fixed/base, signed difference, tariff/read date; hide if the comparison does not equal the latest recorded revision. Unknown components not filled; difference not a billing error. The lead still owns current authority/identity proof and actual wiring. New UI fixture uses synthetic comparison and corrected bill to verify stale comparison cannot appear twice.
- Recheck official IESCO table and NEPRA index: no base rate difference found, later Dec 8 forward-looking fuel adjustment excluded explicitly. Reverify before actual live use/extension.

## Scope integrity and release discipline

Prior independent build/device success applies to code pin, not new corrective source until new CI passes. Rechecked original vs audited mixed UI source: BillEditor suffix unchanged, crop Canvas overlay unchanged, existing historical/replay/maintenance/report side-effect and repository calls unchanged; new finance observations read-only. No actual electricity changes, database migrations, source identity, permissions, external services or protected host edits. Final profile on earlier UI pin measures only the unchanged Home/row/tab/scroll workload. Do not represent it as full production performance. New financial calculations and optional disclosure are not covered by that workload.

Acceptance checklist for lead: actual owner-reviewed association and billing terms, authority + generation fencing, verified current bill/selection/source revision, stale invalidation, viewer cannot independently calculate, explicit rate/period/identity match for current and historical costs, qualified weather input or explicit baseline-only, safe multi-phone manual/fault/pump/commissioning checks, full regression and actual TalkBack/owner review. No private information or live equipment used. Retain branch isolation; no premature 100% claim while tests or dependencies remain pending.

## Verification update

Final reversed-order profiling job 148417045252 succeeded on 8cb941d2; artifact 16300882754 independently hash-verified, see [FINAL_PROFILE.md](profile/FINAL_PROFILE.md). The earlier syntax issue is closed. No new visible regression in 40-image repeat review (36 exact matches, all four changed frames manually compared). Audit's actual app commit 68e5273fb7e6b75f19b95d1ff057887e4efe3df0 scope passed. Its APK/device verification were failure / in_progress at this checkpoint. New application cases require their own result; not certified on inherited tests. This evidence-only update leaves app/test bytes unchanged. The independent package is not the full integrated app. No 100% certification before new tests and external acceptance gates.
