# Step 15: full requirements audit

> **Historical.** Superseded on 10 December 2026 by `docs/TRACEABILITY.md`, the single current status list. Notes below such as "open" or "CI pending" describe earlier commits.

Branch `chatgpt/v2-final-integration`, 10 Dec 2026.

The original audit (`SOLAR_MASTER_AUDIT_REPORT.md`) assessed 70 requirement rows. 47 of them were CI-verified then, and the CI gates still cover them on every run:
- server tests;
- JVM tests;
- emulator tests;
- the Room↔Node tests;
- lint (0 errors, all warnings triaged);
- the schema history.

This document covers the other 23 rows and their status today. Gap and finding numbers refer to `docs/AUDIT_TRACEABILITY.md`, which holds the evidence for each.

| Requirement | At audit | Now | Evidence or reason |
|---|---|---|---|
| F01.usage/chart (missing values read as 0) | PARTIAL | Implemented | GAP-11: `numOrNull`, incomplete days are excluded (Checkpoint 1) |
| F01.429 (provider suspension) | PARTIAL | Implemented | GAP-12, CP1-06: monotonic lower bounds; installation-wide journaled cooldown; host collector honours it |
| F02.orphan-lease | PARTIAL | Implemented | GAP-14, CP1-01, CP1-02: the current controller reviews an uncertain write; the lifecycle is bound to one session |
| F05.transport (authenticated transport) | PARTIAL | Implemented | GAP-03: local HTTPS with all 11 amendments; `tls.test.js`, `LocalHttpsTest` against the real host |
| F05.updater (authentic update) | IMPLEMENTED (UNVERIFIED) | Implemented | IMP-10: a download is offered only if it is this app, the expected newer build, and signed by the installed app's certificate; Android's installer enforces the same signer |
| D01.migrations | Partial path | Implemented | GAP-16, CP1-04: upgrade from released schema 1 on a device; schema history 1–14 rebuilt and checked in CI; migration failure tests; no destructive fallback |
| D01.identity | PARTIAL | Implemented | GAP-06, CP1-04: equipment-bound sources, days, models and confirmations |
| D01.retention | IMPLEMENTED (UNVERIFIED) | Implemented | IMP-11: the decision log is kept for 180 days |
| D03 (outage, isolation, rejection, trip) | PARTIAL | Implemented | GAP-02, CP1-03: `OpenCause` with `BreakerRecord`; UNKNOWN across gaps |
| T01.discovery (consented) | PARTIAL | Implemented | GAP-17: no automatic sweep; owner-initiated search, Tuya-port hosts only |
| T03 (cloud history import) | Not started (by design) | Implemented as owner file import | AUD-11: idempotent owner import of the vendor's own exports (CP1-05); no cloud history API is called |
| M01.200 (200 kWh ceiling) | PARTIAL | Implemented | GAP-07: budget exception capped at 200 kWh |
| M04 (allowance and cost prediction feeding decisions) | PARTIAL | Implemented | GAP-09: meter outlook, reserve, runway and exception enter one snapshot; one decision card explains it. Cost after 31 Dec 2026 waits for an official tariff (GAP-08) |
| A02.budget-exception | NOT STARTED | Implemented | GAP-07 |
| A02.external-change (hold, never a command war) | NOT STARTED | Implemented | CP1-03: an unexplained opening is OPEN_CAUSE_EXTERNAL_UNEXPLAINED (a safety hold); the app never recloses it |
| A05 (commissioning before actuation) | Owner gate | Owner gate | `NoActuator`; commissioning facts are all false; separate approval |
| B03.temperature | IMPLEMENTED (UNVERIFIED) | Implemented (simulation) | `AdaptiveChargeRecoveryTest`; no command path exists |
| H03 (equipment book shared) | Not verified | Implemented | GAP-18: replicated, controller-only |
| H04.alerts (shared alerts) | PARTIAL | Implemented | GAP-04: `alert.event` |
| S02.lifecycle (service and watchdog on a real device) | IMPLEMENTED (UNVERIFIED) | Owner gate | Needs a real phone over days; part of step 16 |
| S02.backup (encrypted recovery) | PARTIAL | Implemented | GAP-15: `RecoveryPackage` |
| U02 (progressive disclosure) | PARTIAL | Implemented | GAP-19: Energy has 3 tabs and Activity 4 |
| U03 (screenshots, accessibility, performance) | NOT STARTED | Partly done | CI uploads the product screenshots (GAP-05). New controls expose their roles. Visual and performance acceptance on a real phone is the owner's review |

## Corrective findings and amendments

- **CP1-01 to CP1-08:** all implemented; see `docs/CHECKPOINT_2_REPORT.md` and the traceability record.
- **AUD-01 to AUD-12:** implemented, with one exception. AUD-01's credential custody change is reserved for separate approval (HTTPS amendment 9).

## Owner and physical gates (not software work)

1. Commissioning and any actuation (A05, step 16). This includes the motor restart check and the recovery policy.
2. The official IESCO tariff for 2027, once NEPRA notifies it (GAP-08). Adding it is a reviewed data change.
3. Optional paid AI (I01/I02). It stays off until the owner configures and approves it.
4. Real-device lifecycle, visual and performance acceptance (S02, U03).
5. A credential custody change (AUD-01 / HTTPS amendment 9).
6. Publishing a release. The CI APK is signed with the owner's key from the repository secrets, but a GitHub release is created only from `main`, and merging needs the owner's approval.
