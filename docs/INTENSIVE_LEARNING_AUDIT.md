# Intensive learning — independent requirement audit (2026-12-11)

Baseline: 399333f285297143d77bbb65ad27ae9dbb989c04 (accepted run 48661630545).
Reviewed head: 1a62e03edd81eca5f78434657ba0fd0fa5f59883.
Scope: implementation branch only; no live API, deployment, release, production credential, or physical command.

**NOT production ready. No IL requirement is fully accepted until its complete production call path and failure cases are verified.** Existing baseline features are dependencies, not proof of integration. This audit supersedes older broad milestone estimates.

| Requirement | Evidence present | Missing / acceptance gates |
|---|---|---|
| IL-01 Secure Claude API | Fixed endpoint, server-only adapter, closed structured schema, local semantic validation, request/response caps, timeout/cancel, backoff, fake provider, model-specific accounting. This audit adds allowlisted config and encrypted vault fields, secret scan and ignore rules. | Real server config factory; no live credential or request; confirm exact model/rates/credit; prove diagnostics redact and credential restoration cannot activate spending; bounded provider failures and crash recovery. |
| IL-02 Durable campaign | Immutable owner authorization, unique campaign ID, installation binding, 25-day start/end, phase, slot coverage, spending and stop/finish. Audit requires fresh observation after restart and clamps delayed expiry progress. | Owner authentication and explicit eligible-credit isolation, trusted real telemetry (not demo/emulator), bind authorization to reviewed model/pricing and server installation, persist financial state in recoverable backup, detect rollback/missing state, no activation from restored credentials. |
| IL-03 High-frequency consultations | Durable fingerprints, singleton in-flight request, 30-minute routine cadence and global one-minute limit. Audit removes automatic event-rate privilege from persistent essential triggers. | Production scheduler, server-verified significant event qualification, priority/pacing over 25 days, material-change thresholds, stable dedup across phones and equipment, no repeated near-identical evidence, retry controls, authority/generation fence. |
| IL-04 Five phases | Phase calculation and distinct prompt priorities; duration separate from evidence coverage. | Evidence packages for every phase (load, outages, generation, recovery, measured usable battery capacity, headroom, forecasts, competing outcomes, replay and consolidation). Phase focus advisory, significant events supersede; no inferred temperature/health or unsupported savings. |
| IL-05 Event opportunities | Existing allowlisted triggers reused and bounded. | Prove real-event evidence for outage recovery, rapid discharge, poor recovery, forecast shortfall, heavy load, bad outcome, disagreement, replacement, meter pressure and efficiency; do not fabricate or pay for unchanged anomalies. |
| IL-06 Permanent knowledge | Existing consult-2 parser, provider/model/campaign provenance, atomic server ledger report + cost, stale-authority quarantine. | Android Room consultation + existing KnowledgeRepository lifecycle; validation reason, later measured outcomes, conflict/duplicate revisions, equipment epochs, encrypted archive and cross-phone recovery; server response replay/read path after completion; confirm OpenAI uses learned knowledge, not Claude-specific knowledge database. |
| IL-07 Daily reviews | Daily reservation opportunity exists. | Build qualified day-boundary evidence, prediction vs observed outcomes, missed opportunities, new/supported/conflicting principles and next questions; persist report into existing archive; no generic raw DB upload. |
| IL-08 Spending | Integer micro-USD lifetime cap, margin, reservation before dispatch, uncertainty retained, restart/month rollover, actual usage, reviewed model price and conservative context bound. Audit terminates unusable allowance safely. | Owner verify balance, model, expiration, eligibility and purchased-credit/auto-reload isolation. Provider-side workspace cap; no actual balance API assumption; reconcile unknown outcomes and backup loss; immutable pricing/credential scope, priority allocation; conservative bound may leave funds unused. |
| IL-09 OpenAI transition | Durable terminal state, no new Claude after expiry, outstanding settlement. | Route normal OpenAI only if separately authorized, otherwise local; never fallback on transient errors; restore normal frequency; consolidated report and permanent handoff, no data/identity reset. |
| IL-10 Safety | No actuation code changed. Existing validators constrain numeric proposal kinds. No live routing. | End-to-end authority, no switching/settings/current/protection/commissioning bypass; actual deterministic replay and acceptance, local planner continues; distinguish observed/inferred/simulated/validated/unresolved, physical actuation disabled. |
| IL-11 Premium UI | Server status fields only. | One-time owner setup, compact day/phase, days remaining, observation coverage, provider, consultations, validated/unresolved knowledge, allowance/cost status and completion report; no invented intelligence/savings score. |
| IL-12 Verification | Adapter, campaign, advisor fake-provider suites; emulator branch enabled without sign/publish. | Current commit CI verification, production route tests, backup/restore, device tests for phase/scheduling/knowledge/fallback/replay, malicious responses and all safety invariants; reconcile against latest accepted integration branch before handoff. |

## Review findings and design decisions

- Campaign freshness on restart must come from a new qualified live observation, not persisted history. Credit expiration may occur during server downtime; elapsed status cannot claim additional observation days.
- Event priority is not event freshness. A repeating essential trigger does not bypass 30-minute cadence absent separately qualified server evidence.
- If the remaining allowance is less than the fixed reviewed worst-case reservation, and no active request can free reserved money, stop with insufficient-safe-reserve rather than spend outside authorization. This can leave some credit unused. Do not automatically relax the bound.
- Claude credential recovery uses the existing encrypted vault. It does not restore campaign financial authority. Never include an API key in APK, logs or reports. Financial journals are private runtime data; the recovery design must restore the verified ledger or require explicit reconciliation.
- **Critical unresolved:** existing Android code uses one local request key per trigger/day; normal route still invokes OpenAI; no real qualification of observations, production campaign routing, daily reviews or final handoff exists yet. Do not enable actual Claude spending until these paths are implemented and verified.
- Official Anthropic references: https://platform.claude.com/docs/en/about-claude/api-credits-for-subscribers and https://platform.claude.com/docs/en/about-claude/pricing and https://platform.claude.com/docs/en/build-with-claude/context-windows. Included credits expire each billing cycle; other purchased credits or auto-reload may otherwise be used. Confirm credit-only account/workspace before owner authorization.

## CI evidence as of review

- Adapter run [48674232204](https://github.com/nisar87/Inverter_Management/actions/runs/48674232204): server and JVM steps passed, complete Android/build not yet established.
- Campaign run [48674625612](https://github.com/nisar87/Inverter_Management/actions/runs/48674625612): server and JVM steps passed, complete Android/build not yet established.
- Advisor run [48675035403](https://github.com/nisar87/Inverter_Management/actions/runs/48675035403): server step passed; JVM and Android/build in progress at inspection.
- This audit's additional changes require their own full CI evidence. No tests claimed passed before results are observed.

## Order of remaining implementation

1. Secure startup factory, authenticated owner authorization and verified financial recovery; explicitly confirm credits and price (never assume account balance).
2. Real server telemetry qualification, authority/equipment fencing, safe provider routing and owner-only status/stop controls, with integration tests.
3. Android proactive cadence and meaningful observation/episode evidence, existing Room knowledge pipeline and archive/sync, plus real daily reviews and consolidation.
4. Provider transition, UI and recovery checks, integration-conflict review, final traceability and exact commit/CI links.

No merge, release, signing, deployment or live paid request authorized by this audit.

## Subsequent checkpoint

Production runtime and owner/device route wiring added; see traceability checkpoint. This is partial acceptance of IL-01/02/03/08/09 only. Live operation remains unauthorized. Daily reviews and phase-specific rich evidence, permanent Android receipt recovery, independent off-host financial state recovery, UI and complete device verification are still required.

## Updated implementation and acceptance checkpoint

Reviewed source head: `7d1bbc7750ab93829450fdbf9b35fbf5ebd50442`. The following matrix supersedes the missing-implementation statements in the historical audit above; it does not supersede the production acceptance gates. No requirement is certified production-ready by this checkpoint.

| ID | Current source evidence | Remaining acceptance / implementation |
|---|---|---|
| IL-01 | Production runtime, Claude adapter, reviewed pricing and vault configuration; bounded schema and fake-provider tests. | Full deployment configuration and independent account/model/credit eligibility confirmation; redaction and failure-path acceptance on the integrated build. |
| IL-02 | Owner-only setup and immutable credit authorization; current installation/history/pricing binding; fresh observation start, durable expiry and terminal state, archive-only restoration. | Live installation commissioning is not authorized; verify real owner setup, all restart/recovery scenarios and independent credit-only isolation. |
| IL-03 | Routine and daily cadence, current controller status, event fingerprint, one-in-flight and cooldown fences; Android scheduling. | Device execution and integrated pacing/authority race tests; verify realistic 25-day use and conservative reservation headroom without actual paid calls. |
| IL-04 | Five phase prompts and current-equipment telemetry context plus planning estimates; phase-aware deduplication. | Review completeness of each phase's evidence; do not claim measured capacity, savings or strategy effectiveness from estimates; verify final consolidation quality. |
| IL-05 | Grid return/loss, load step, battery-voltage decline, PV drop and prospective night-demand/solar-shortfall events independently screened by server; other existing advisory triggers retain routine admission. | Further independent qualification of prolonged poor recovery, meter pressure, efficiency and conflicting outcome/equipment/knowledge events where appropriate; test restart, sparse data and authority transitions. |
| IL-06 | Atomic paid-response ledger; Room validation and provenance, archived receipt recovery, same-database provider handoff, per-installation knowledge and equipment scoping. | Complete real-device validation, duplicate and conflict recovery, archive round-trip and safe explicit reconciliation of ambiguous legacy natural-key/epoch collisions (no automatic reassignment). |
| IL-07 | Qualified daily snapshots, separate optional AI review, coverage and outcome evidence, persisted report and Learning display. Prospective plan records now survive compaction during comparison windows. | Audit all report fields and unsupported gaps; verify complete/partial-day and replay outcomes on integrated device/backup paths. |
| IL-08 | Lifetime accounting, conservative reservation, no automatic renewal, checkpoint witness, encrypted off-host copies and permanent archive-only restore. | Verify owner actual credit and pricing; end-to-end Drive recovery drill with existing owner authorization; independent reconciliation of any charges after a backup or total witness loss before further paid use. |
| IL-09 | No normal provider dispatch during campaign; separately authorized OpenAI transition only after safe terminal completion report; bounded validated principles reused across providers. | Full Android handoff and restored-controller tests; independently review real provider-routing acceptance; no production transition authorized. |
| IL-10 | Provider suggestions remain advisory, no new actuation path; existing deterministic validation, authority and commissioning fences retained. | Reconcile with current integration branch and run full control/safety, simulation and malformed-response acceptance. Do not infer physical verification from server or JVM results. |
| IL-11 | Owner web setup, campaign status, daily reviews, completion report, verified-backup status, scoped Learning views and legacy equipment conflict disclosure. | Device/UI accessibility and premium UX review; verify stale data and authority/account transition displays. |
| IL-12 | Automated adapter, campaign, HTTP, event/history, archive, JVM and Room fixtures; branch-specific Android instrumentation. | Complete current-head full CI, inspect actual instrumentation results, exercise recovery and integration with lead branch; provide final reproducible acceptance report. |

### Verified CI evidence at this checkpoint

- [48683317241](https://github.com/nisar87/Inverter_Management/actions/runs/48683317241) (83aed17): build completed successfully; credential scan, server and JVM suites passed; instrumentation compiled, device execution not yet complete at inspection.
- [48684142318](https://github.com/nisar87/Inverter_Management/actions/runs/48684142318) (cc881c0): build completed successfully; credential scan, server and JVM passed; instrumentation compiled, device execution still in progress at inspection. Includes file-backed compaction/restart and real minute-history full-day regression.
- [48684408252](https://github.com/nisar87/Inverter_Management/actions/runs/48684408252) (696f8cd): credential scan, server and JVM passed; instrumentation compiled; remaining build/device steps not yet complete at inspection.
- [48685164137](https://github.com/nisar87/Inverter_Management/actions/runs/48685164137) (7d1bbc7): credential scan passed; remaining test/build/device steps in progress at inspection. The equipment-profile and UI scope fixture has not yet been verified on a device.

### Important limits and next acceptance steps

The new scoped profile code intentionally retains the existing global epoch and revision keys to avoid an unreviewed schema/archive migration. A conflicting foreign or retired epoch is preserved and disclosed, not adopted. No live provider credit, real Drive upload/restore, physical setting, or latest integrated-branch compatibility has been independently verified. Local and off-host financial evidence cannot prove that a provider has made no later charges. Do not enable paid dispatch by deleting the recovery hold, creating a fresh ledger, or assuming a restored balance. Verify the current CI results and the remaining qualified-event, recovery and legacy-reconciliation work before final sign-off.

## Handover checkpoint

The [integration handover report](INTENSIVE_LEARNING_REPORT.md) supersedes the older progress matrix where it describes later delivered features and explicitly lists remaining acceptance conditions. Read-only comparison at a80314d versus a6e8453 found two shared modified files (workflow and existing fixture allowlist). Full Android execution and actual Drive restoration remain unverified. No merge, release, deployment or paid dispatch authorized.

## Final verification before merge (2026-12-11, integration review)

Scope: the learning branch merged with the v2 integration branch. This section supersedes the older statements above.
No live paid request, deployment of a server, or physical command was made.

Verified by reading the production call paths and running the suites:

- Server suite: 296 tests, all passing locally (node --test test/*.test.js), including the campaign, advisor, runtime, outcomes, backup and recovery suites.
- Claude prices and model names in `server/ai-claude-pricing.js` match Anthropic's published pricing on 2026-12-11:
  claude-sonnet-5-5 at 2 / 10 USD per million input / output tokens and claude-opus-5-5 at 4 / 20; cache-read and cache-write rates also match.
  The owner still confirms the price at activation (`confirmedStandardPricing`).
- The AI code has no path to the breaker, inverter settings, charging current, protection limits or controller authority.
- Live Claude requests need `INTENSIVE_LIVE_ENABLED=1` and `ANTHROPIC_API_KEY` on the server, plus the owner's authorization of the allowance. Without all of them nothing is sent or spent.
- The Android opt-in is scoped to the installation. Two instrumented tests selected a new installation after enabling AI; they were corrected to enable it afterwards. The production permission rule was not weakened.

Decisions on items the brief lists but that are deliberately not separate paid triggers:

- Meter-budget pressure and "efficiency opportunity" have no measured trigger rule that avoids speculation (the app holds no tariff slab limit to compare against).
  The conditional finance estimate (projected units, partial modelled charge, days to meter reading) is included in every consultation and in the daily review, so the teacher sees it without a separate paid event.
- Equipment replacement is handled by equipment-epoch isolation of knowledge, not by a paid event.

Still not provable without the owner and real services (cannot be certified by fake-service tests):

- A live Claude request, real credit eligibility and expiry, and a real OpenAI return after day 25.
- Real Google Drive backup and restore of the encrypted financial archive.
- Visual and accessibility review of the Learning screen on a phone.
- Seasonal and long-term battery knowledge: 25 days cannot establish it.
