# Audit traceability (current)

Started 10 December 2026 from audited checkpoint `8e48a0052729db17c6b0da53771f67c982e8192d`.
Sources: the independent audit (GAP-01 … GAP-22), the reviewer's amendments (AUD-01 … AUD-12), the checkpoint-1 findings (CP1-01 … CP1-08), the Revision 4 specification and later owner requirements.
This file is the single current status list. Older trackers remain as history; where they disagree, this file and the source win.

Status values: `OPEN`, `IN PROGRESS`, `IMPLEMENTED` (code + tests on this branch, awaiting review), `CI VERIFIED` (exact-SHA run cited), `REVIEWED` (external reviewer accepted), `OWNER/PHYSICAL GATE`.
Green CI alone never closes an item.

## Approved order

| Step | Scope | Items |
|---|---|---|
| 1 | Evidence hygiene, test discovery, lint | GAP-05, GAP-21, AUD-12 (evidence part) |
| 2 | Reconnection safety and command interlocks | GAP-02, AUD-02 |
| 3 | Authority, command ordering, durable recovery, transfer | GAP-10, GAP-14, AUD-01, AUD-03 |
| 4 | Parser, freshness, provider budget | GAP-11, GAP-12, AUD-07 |
| 5 | Identity-bound history and migrations | GAP-06, GAP-16, AUD-04 |
| 6 | First and recurring linked billing | GAP-01, GAP-13, AUD-05 |
| 7 | Secure local HTTPS pairing | GAP-03, AUD-06 |
| 8 | Shared alerts, reports, maintenance, evidence | GAP-04, GAP-18, AUD-08 |
| 9 | Unified decision and optimization engine | GAP-09, AUD-09 |
| 10 | Adaptive recovery and budget exceptions | GAP-07, AUD-10 (exceptions), B03 |
| 11 | Tariff versioning (research starts early) | GAP-08, AUD-10 (tariffs) |
| 12 | Optional AI and historical import fallback | AUD-11, I01, I02, T03 |
| 13 | Encrypted recovery, performance | GAP-15, AUD-12 (backup), IMP-05, IMP-08, IMP-09, IMP-11 |
| 14 | Interface simplification and visual acceptance | GAP-19, GAP-05, U01–U03 |
| 15 | Comprehensive requirements audit | all |
| 16 | Real-world validation and commissioning (separate approval) | GAP-22, A05 |

Independent cleanup items (GAP-17, GAP-20, IMP-10, IMP-12) are scheduled with the nearest step that touches the same files.

## Item status

| Item | Summary | Step | Status | Evidence |
|---|---|---|---|---|
| GAP-01 / AUD-05 | Linked installations cannot record first or subsequent bills | 6 | IMPLEMENTED | Controller records first and later bills with the same identity checks as standalone; server accepts `bill.record` from the controller only, in exact predecessor order. Remaining: billed-month attestation UI on linked installs, meter/source replacement workflow, Compose tests | Completed with CP1-07 (authority-bound upload, status, account digest).
| GAP-02 / AUD-02 | Reclose of an open breaker of unknown cause; full command interlocks | 2 | CI VERIFIED | `c0fd1d5`, `60ce54f`; run 48437783050: JVM 632/632 (26 new: `CommandInterlocksTest`, engine open-cause tests, executor interlock tests), emulator 72/72 |
| GAP-03 / AUD-06 | No authenticated local HTTPS transport | 7 | IMPLEMENTED | See "Secure local HTTPS" below |
| GAP-04 / AUD-08 | Secondary phones receive no alerts; shared product completeness | 8 | IMPLEMENTED (alerts) | `alert.event` (controller-only, one fact per firing, retained 60 days); master outbox sent at once and retried from the shared-data loop; other phones log every alert and notify only once and only while recent (6 h), respecting snooze; `SharedAlertsTest` (2), server (+1). Maintenance, bills, meters, days, preferences and finance were already shared |
| GAP-05 / AUD-12 | Integrated screenshots discarded by CI | 1 | CI VERIFIED | `cb28bb6`, run 48435333245: 42 product-review files pulled and uploaded (emulator-review 5.7 MB) |
| GAP-06 / AUD-04 | History not bound to installation, equipment, counter and source identity | 5 | CI VERIFIED | `de9e588` + `9873448`, run 48443803437: Room v13 `history_source`, (source, time) keys, legacy UNVERIFIED, owner confirmation, replacement epochs; `HistoryIdentityTest`; device v12→13 identity test. Not yet bound: `day_usage` daily totals (vendor account aggregate) and viewer-side replacement events |
| GAP-07 / AUD-10 | No explicit, audited budget exception | 10 | IMPLEMENTED | `BudgetException` (one meter, ceiling > 170 and ≤ 200 kWh, ≤ 48 h, reason required); shared owner facts `budget.exception` / `.close` with an audit trail naming who opened and closed it, never silently widened; lifts only the budget check of the owner's own manual ON (Keep ON or a manual request), never an automatic decision and never another interlock; unknown baseline never lifted; Keep ON card shows it in force and ends it. `BudgetExceptionTest` (5), server (+1) |
| GAP-08 / AUD-10 | Tariff catalog evidence ends 31 Dec 2026 | 11 | IMPLEMENTED (renewal path); data pending an official notification | Searched NEPRA on 10 Dec 2026: no notified IESCO schedule for 2027 yet (proceedings cover July–Dec 2026; rebasing is notified in July). No rates are guessed. After the verified period the finance views say the tariff for this period is not yet verified and name the last verified day; adding a schedule is a reviewed data change with source and effective dates. `TariffRenewalTest` (1) |
| GAP-09 / AUD-09 | No unified, time-consistent decision context | 9 | IMPLEMENTED (decision card) | One snapshot per tick feeds the engine, the interlocks (same `scopedEvidence`) and `DecisionBriefs.build`; Home shows one Decision card (action, deciding reason with safety interlocks first, what would change it); `DecisionBriefTest` (3). Forecast, budget exception, reserve and runway are inputs of that one snapshot |
| GAP-10 / AUD-01 | Unenrolled or reinstalled phone with vendor credentials acts as standalone; entry points disagree on membership | 3 (rule), 7 (custody) | IMPLEMENTED (rule); custody OWNER GATE | `DecisionAuthority` rule used by every decision entry point; design in `docs/OWNERSHIP_AND_ENROLLMENT.md`; host custody and standalone declaration scheduled with step 7 | Credential custody change is reserved for separate approval (HTTPS amendment 9).
| GAP-11 / AUD-07 | Missing usage and chart values parsed as zero | 4 | CI VERIFIED | `1a836b5`, run 48441291634: `ProviderDataQualityTest`; JVM 649/649, emulator 72/72 |
| GAP-12 / AUD-07 | 429/Retry-After, clock rollback and transfer handling in the provider budget | 4 | CI VERIFIED | `1a836b5`, run 48441291634: `ProviderBudget` (monotonic window, dual-clock pause, bounded Retry-After). | Transfer: the existing 90 s quiet period after authority change and the server-shared vendor wait cover the 60 s provider window (`work-lease.test.js`) |
| GAP-13 / AUD-05 | Bill corrections bypass authority | 6 | IMPLEMENTED | Corrections need `mayRecord()`; viewer corrections stay pending locally and are never forced onto the server; a correction is uploaded only under the authority that confirmed it (CP1-07) |
| GAP-14 / AUD-03 | Command lease taken before the local journal entry; recovery | 3 | CI VERIFIED | `5d48516`, run 48439517794: JVM 642/642, emulator 72/72 (device `UpgradeTest` validates 11→12 against Room). Room v12 operation identity; PREPARED → lease → REQUESTED; NOT_SENT vs UNCONFIRMED; review from a fresh reading, recorded as REVIEWED, never CONFIRMED |
| GAP-15 / AUD-12 | Backup is plaintext and limited; needs encrypted, versioned recovery | 13 | IMPLEMENTED | `RecoveryPackage` v2: AES-256-GCM, PBKDF2-HMAC-SHA256 210 000 iterations, authenticated header, passphrase ≥ 10; contents: portable settings, daily totals with their inverter tag, confirmed bills; never secrets; restore keeps day tags only for the same inverter, never replaces existing bills, restored bills held for review on a linked installation; the old plain backup still restores. `RecoveryPackageTest` (3) |
| GAP-16 / AUD-04 | No device upgrade test from released v1; schema history not committed | 5 | CI VERIFIED | run 48443803437: device `releasedV1DatabaseUpgradesThroughEveryMigrationAndKeepsItsHistory` passed; schemas 11–13 committed; 1–10 still to be regenerated from their commits |
| GAP-17 | Automatic whole-subnet breaker rediscovery | 5 | IMPLEMENTED | No automatic scan: after repeated failures the owner is told to use Settings → Find the breaker again; the owner-initiated search sends a handshake only to hosts that offer the Tuya port |
| GAP-18 / AUD-08 | Verify existing maintenance/equipment synchronization | 8 | IMPLEMENTED | Verified: maintenance tasks and completions were shared (`maint.row`, natural keys; covered by the Room↔Node round trip). Added: the equipment book is replicated (`equipment.asset` upsert whose revision never goes back, `equipment.record` one fact each), controller-only; on a linked installation only the master edits it; other phones apply entries in order; server test (+1) |
| GAP-19 | Energy has 5 and Activity 7 sub-tabs | 14 | IMPLEMENTED | Energy: Meters, Usage (History · Loads), Outlook (Forecast · Battery); Activity: Log (Decisions · Switching · Changes), Alerts, Care (Maintenance · Reports), Phones; related views chosen inside the tab (tab role and selection exposed to accessibility); earlier view numbering kept so every link still opens the right view. Visual acceptance remains the owner's review of the CI screenshots |
| GAP-20 | Dead legacy meter engine and unused views | 5 | IMPLEMENTED | Removed `MeterEngine.check()` (pump-estimate allowance, no callers), its private helper, and `SimController.meterView()` |
| GAP-21 | Incomplete local test discovery, unverified lint, stale docs | 1 | CI VERIFIED | `cb28bb6`, run 48435333245: JVM 606/606 by name; emulator 72/72 by name (64 main + 8 Room↔Node); lint Error 0 / Fatal 0 / Warning 28 / Information 1; `npm test` 152/152 |
| GAP-22 | Physical facts unverified (breaker duty, fault bits, restore, pump restart, battery limits) | 16 | OWNER/PHYSICAL GATE | |
| AUD-11 | Complete optional AI and Tuya history fallback without paid calls | 12 | IMPLEMENTED | AI fallback: `LocalReport` summarises each completed period on the phone from the same sanitized evidence (trusted days only), shown whenever AI is off, paused, unreachable or there is no server; no network, no cost (`LocalReportTest`). History fallback: owner file import of the vendor's own exports (`TelemetryImport`, idempotent per CP1-05); no cloud history API is called. Optional paid AI stays off until the owner configures and approves it |

## Final audit corrections (FINAL-01 … FINAL-10)

See `docs/FINAL_AUDIT_REPORT.md` for each item's code, tests, CI evidence (run 48468020714 at `f82548b`) and limits. All ten are IMPLEMENTED and await independent review.

## Checkpoint-1 findings (review of `41c5a5d`)

| Item | Summary | Status | Evidence |
|---|---|---|---|
| CP1-01 | Server refused `command.review` from any phone but the original; cross-controller recovery claimed but not possible | IMPLEMENTED | Current controller may review; original requester, operation id, equipment kept; viewer/revoked/stale refused; `server/test/command-recovery.test.js` (7), `RealServerTest#aNewControllerReviews…` |
| CP1-02 | Command lifecycle not bound to one captured installation/authority/equipment session | IMPLEMENTED | `CommandRunner` + `OperationSession`; Room 13→14 `equipmentId`; lease/send/read-back/finish/review/recovery bound to the session; `CommandRunnerTest` (13) through the production door |
| CP1-03 | Interlock evidence gaps (unknown dwell, missing transition history, executor page snapshot, scoped evidence, persisted open cause, reserve/essential supply) | IMPLEMENTED | `BreakerRecord` (scope = installation membership + breaker identity; continuity ≤ 180 s on a forward clock; change across a gap counted as now; open cause UNKNOWN across any gap, restart or scope change); `DWELL_UNKNOWN`/`TRANSITION_STATE_UNKNOWN` in interlocks and engine; executor re-reads unresolved requests at time of use (read failure = unknown); unresolved evidence bound to the current generation and ≤ 15 s; simulation and manual requests share one `scopedEvidence` (live authority and instruction); OFF needs reserve lower bound ≥ requirement and battery runway ≥ 120 min at the observed load (`RESERVE_*`, `RUNWAY_*`). `BreakerRecordTest` (7), `CommandInterlocksTest` (+3) |
| CP1-04 | History binding incomplete (daily totals, models, epochs transactional, stale pointers, cross-phone, equal-priority conflicts, selective confirmation, schema history) | IMPLEMENTED | Shared `equipment.epoch` (controller-only; initial once, replacement only after); book-first durable reconciliation; stale-pointer fix. Daily totals tagged with the inverter identity only on/after its start (back-filled earlier days stay untagged), tag shared with each day (`day.row.equipment`); forecasts, tuner and AI evidence use only current-equipment or confirmed days. An identity change starts a new configuration generation, rebuilding every derived cache (battery model key includes the identity); decisions record the equipment. Equal-priority readings for one instant: identical = one, different = left out. Owner confirmation is a date range, shared (`history.confirm`, current equipment only, natural key) and applied identically on each phone; agreeing readings move to a verified source, disagreements stay unconfirmed. Rotation (new provisional source), transfer (no identity change), replacement (new identity) and new installation (new scope) are distinct. Schema history 1–14 rebuilt from the migration steps (`app/schemas/history-sql`, CI `--check`); migration failure tests (mid-step failure rolls back with data, newer version, missing path); no destructive fallback (CI grep). Tests: `DayBindingTest` (5), `RangeConfirmationTest` (2), `MigrationFailureTest` (3), server (1) |
| CP1-05 | Re-import duplicates readings (new source per import) | IMPLEMENTED | `ImportPlan`: content identity per epoch (same file → same source), at most one imported reading per minute per epoch, conflicts counted and left out, bounded (a year of minutes, 96 MB), chunked transactions, resumable by re-import; status kept on the source; `ImportPlanTest` (6) |
| CP1-06 | Rate window still reconstructed from wall time; server/phone accounting; longer cooldowns across transfer | IMPLEMENTED | Phone: window and pauses use only monotonic lower bounds of elapsed time with a persisted progress mark (reboot credits only time since boot); wall time may only lengthen a pause within its length. Installation: `provider.cooldown` journaled, controller-only (host collector via `hostCooldown`), enforced monotonically, survives restart crediting at most the recorded duration; the phone records it at once and retries the exact payload; the host poller honours it and handles 429 with bounded Retry-After. Window across a transfer: old lease ≤ 15 s, new collector waits ≥ 90 s, so the 60 s windows never overlap. `provider-cooldown.test.js` (5), `ProviderDataQualityTest` (+3) |
| CP1-07 | Linked billing lifecycle incomplete (account identity, epochs, predecessor, pending/rejected, replacement, reconciliation) | IMPLEMENTED | Done: authoritative opaque account digest on the server binding (salted with the installation's billing stream; any controller matches a bill to its slot without another phone's table or re-entering identifiers); a bound slot is never re-bound (`slot_bound`), one account never occupies both meters, legacy bindings identified only by the phone holding the identity (`identify`), explicit replacement with exact predecessor (`replace`, local identity swapped in one transaction after the server record); bill.record controller-only with exact predecessor (earlier); each bill records the authority that confirmed it and uploads only under it (an earlier controller's or standalone bill waits for the owner's review); per-bill status confirmed / waiting / rejected / held for review shown on the bill screen; lost acknowledgement recovered by retrying the same operation id. Tests: billing-registry (+1, 1 amended), codec (+2). New master through the real client and server: `RealServerTest#aNewMasterMatchesTheBoundAccount…`. Anchor and invoice reconciliation keep their existing rules (an account replacement starts a new epoch with no period or months, so no earlier evidence is reused) |
| CP1-08 | Intermittent `AuthorityGateTest`; no lint error gate; warnings untriaged | IMPLEMENTED | Two mechanisms, both reproduced deterministically: (1) `App.onCreate` starts the production loops in the instrumentation process; a loop tick between the clock step and the assertion renewed the lease (`AuthorityGateTest#aLoopTick…`); (2) the scheduled workers (`SyncWorker`, `TunerWorker`, `MaintenanceWorker`) also call `sync()`, which withdraws the lease while it runs (fail-closed), so an overlap read "not allowed" (`AuthorityGateTest#anOverlappingSync…`, latches, no sleeps). Fix: every background caller goes through `backgroundSync()`, checked under the sync lock; `stopLoop()` quiesces and drains an in-flight sync. Lint gate: 0 Error/Fatal and no warning outside `scripts/lint_baseline.tsv` (each triaged); fixed boot receiver action check and Android 12+ extraction rules (28 → 26 warnings) |

## Corrections to the audit accepted from review

- `BillScannerDeviceTest` ran in the combined emulator suite; device OCR coverage is not missing.
- The Data screen already has a limited plaintext backup/restore; step 13 extends it rather than starting from nothing.
- Existing maintenance rows already synchronize; step 8 verifies rather than replaces that mechanism.

## Evidence baseline after step 1 (`cb28bb6`)

- Lint: 0 Error, 0 Fatal, 28 Warning (15 GradleDependency, 3 HardcodedText in the widget layout, and one each of BatteryLife, DataExtractionRules, ExifInterface, GetInstance (ECB in the Tuya 3.4 protocol, required by the device), ModifierParameter, ObsoleteSdkInt, OldTargetApi, Overdraw, UnsafeProtectedBroadcastReceiver, UnusedResources), 1 Information. The lint step reports only; a gate on new errors is added once warnings are triaged.
- Room schema history: versions exported by the current build are now committed (`HistoryDatabase/11.json`, `SharedMinuteDatabase/1.json`). Earlier versions 1–10 will be regenerated from their historical commits in step 5.

## Open test-health items

- `AuthorityGateTest#theMasterMayWorkOnlyWhileTheServerKeepsConfirmingIt` failed once on the emulator (run 48443088978, `9873448`) and
  passed on the next run with identical production code (run 48443803437). Treated as intermittent until proven otherwise; the
  manifest now prints failure stacks to the job log so the next occurrence can be diagnosed. Not to be suppressed or retried away.

## Secure local HTTPS (step 7, with the Checkpoint 1 amendments)

| Item | Status | Evidence |
|---|---|---|
| AUD-06 / GAP-03 local HTTPS, amendments 1–11 | IMPLEMENTED | `server/tls.js`, `server/server.js` (`TLS_MODE`), `core/LocalTls.kt`, pairing link `p`/`i`, fingerprint confirmation on the phone; see `docs/LOCAL_TRANSPORT_DESIGN.md` § Implementation; `server/test/tls.test.js` (4), `LocalHttpsTest` (6) |
