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
