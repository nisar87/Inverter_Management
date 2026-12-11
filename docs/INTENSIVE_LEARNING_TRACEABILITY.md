# Intensive learning traceability — development in progress

Baseline: `399333f285297143d77bbb65ad27ae9dbb989c04`, accepted CI run [48661630545](https://github.com/nisar87/Inverter_Management/actions/runs/48661630545).
Branch: `chatgpt/intensive-learning`. No live API calls, no production credentials, no actuation, no signing or deployment authorization.

| Requirement | Current evidence | Remaining |
|---|---|---|
| IL-01 | `server/ai-claude.js`, fake-fetch tests; existing validators retained | Secure configuration/vault, actual cost reconciliation, provenance wiring, account/model verification, production routing |
| IL-02 | `server/intensive-campaign.js` reuses durable AiBudget journal, installation binding, immutable authorization, start/expiry/stop/restart and observation slots; tests added | Owner and real-telemetry production integration, backup/restore and recovery reconciliation |
| IL-03 | Persistent campaign reservation keys, one in-flight call, 30-minute routine interval, event rate control, daily opportunity and fresh-observation gate | Meaningful evidence fingerprints, phone scheduling and generation fencing on production path |
| IL-04 | Durable elapsed-time phase calculation and separate observed-slot count | Phase-specific evidence and consultation prompts, adaptive priority |
| IL-05 | Existing trigger and evidence allowlists inspected | Qualified new opportunities, production event integration |
| IL-06 | Existing consult-2 response validator inspected | End-to-end preservation and replay validation of Claude results |
| IL-07 | Not implemented | Comprehensive qualified daily review and archival |
| IL-08 | Lifetime immutable allowance, safety margin, durable reservations, atomic cost/result settlement, unknown usage stop, month rollover tests | Provider pricing/token reconciliation, owner-approved account eligibility, financial-state recovery and production gate |
| IL-09 | Durable stop/finish lifecycle and no-new-dispatch gate | Knowledge consolidation, production provider transition and separate OpenAI authorization |
| IL-10 | No control routes changed; adapter has no tools | Full production-path electrical safety verification |
| IL-11 | Not implemented | Learning view, campaign progress and report |
| IL-12 | Adapter and campaign fixtures; branch-specific device CI gate | Execute and independently review full suites; production integration failure scenarios |

Official API references reviewed 2026-12-11:
- https://platform.claude.com/docs/en/build-with-claude/structured-outputs
- https://platform.claude.com/docs/en/api/http/messages
- https://platform.claude.com/docs/en/api/errors
- https://platform.claude.com/docs/en/api/rate-limits
- https://platform.claude.com/docs/en/about-claude/pricing

The existing consult-2 open values object is incompatible with Anthropic's structured output requirements. The adapter transforms it to closed alternatives derived from the existing PRINCIPLES definitions. Original numeric and text limits are enforced by the existing parser, not relaxed. No provider-side tools or automatic request retries. Transformed schema overhead and unexpected cache pricing need conservative reservation and settlement before enabling a live call. Actual available credit and expiration remain unverified and need owner confirmation.

## Campaign ledger checkpoint

The new ledger is not a new knowledge database: it specializes the existing AiBudget financial journal. It cannot be activated at startup. Explicit owner confirmation of first-campaign status and eligible credits is required; loss of the journal blocks activation until owner reconciliation/restore. Counts are distinct half-hour slots with qualified observations, not fabricated continuous telemetry. There is no automatic renewal and no monthly reset. A restart durably converts open reservations to charged unknown outcomes before permitting new work. Missing reported token counts and reservation overruns terminate the campaign; the actual provider charge can exceed an application reservation, so provider-side spending controls and a margin remain necessary. The future caller must supply trusted evidence/authority, immutable pricing and reconciled counters. Current implementation is intentionally disconnected from all production routes.

## Intensive advisor and pricing checkpoint

- Official 2026-12-11 references: https://platform.claude.com/docs/en/models/overview, https://platform.claude.com/docs/en/about-claude/pricing, https://platform.claude.com/docs/en/build-with-claude/context-windows, https://platform.claude.com/docs/en/about-claude/api-credits-for-subscribers.
- `ai-claude-pricing.js`: reviewed Sonnet 5.5 and Opus 5.5 standard direct API prices, explicit model/price confirmation; no default or automatic fallback. Reserve documented context bound at maximum cache write price plus output allowance; actual raw counters reconcile unused reserve. This deliberately leaves some unspendable headroom (roughly $4/$8 depending on model) until a tighter demonstrable bound exists. Unexpected cache writes use the conservative TTL rate, flag estimated cost and terminate; missing/mismatched usage conservatively charges reservation and terminates.
- `intensive-advisor.js`: phase-specific instructions, sanitized existing consult-2 evidence and strict response parser, stable evidence fingerprint including opaque equipment epoch locally (never sent), one reserved dispatch, stale-authority quarantine, credit rejection stop. No direct equipment commands. These are candidate principles only. Offline fixtures cover dedup, authority change, accounting, invalid responses and concurrent work.
- Account credit expiration is tied to the subscription billing cycle, not calendar month. External apps are eligible in principle; actual amount, plan, expiration, model access and purchased-credit/auto-reload isolation still require explicit owner verification. No account or live API accessed.
- IL-01/03/04/05/06/08 are partially implemented; IL-10 remains subject to full production validation. Production server routes, vault/configuration, Android scheduling and durable knowledge/replay integration remain outstanding. No live dispatch can reach this new advisor yet.

## Independent re-audit

See [INTENSIVE_LEARNING_AUDIT.md](INTENSIVE_LEARNING_AUDIT.md) for all IL-01 through IL-12 acceptance gates, concrete production gaps, evidence and next implementation sequence. This revision adds server-only config/vault support, fresh post-restart observation checks, bounded elapsed progress, end-on-unfundable-reserve, and conservative event qualification. No live provider routing enabled; full verification pending.

## Production coordination checkpoint

`server/intensive-runtime.js` and `server/server.js` connect the isolated advisor through the existing authenticated controller consultation route. Owner-only authorization requires confirmed model/rates, available eligible credit, credit-only isolation, first-campaign confirmation and explicit independent OpenAI return choice. Startup never authorizes; `INTENSIVE_LIVE_ENABLED=1` is a separate operator flag not restored by the vault. The production runtime binds authorization to installation, minute-history stream, model, rates and credential fingerprint (private journal only); local witness detects one-sided journal loss or rollback and refuses further spending. Recent corroborated measured vendor status and accepted typed minute evidence are required; no additional vendor traffic. Healthy controller generation, credential and equipment identity are rechecked. Ordinary OpenAI routes are gated during intensive learning or unresolved configuration, no individual Claude error triggers fallback; terminal state may return to separately authorized normal OpenAI, otherwise local. Real HTTP fake-provider tests added. No live credentials or calls. Remaining: independent encrypted financial backup/reconciliation (local witness cannot prove recovery if both files rolled back), real Android cadence, event qualification, permanent Room/archives/replay end-to-end verification, daily reviews, final report/UI and full CI. The observation gate trusts the enrolled controller's measured telemetry and is not vendor-signed attestation.

Recovery follow-up: if an authorized running process loses both journal and witness, dispatch remains blocked. A corrupted or changed minute stream also blocks routing. OpenAI transition requires normal provider configuration and explicit independent owner consent, and campaign status does not label a Claude model as OpenAI. Added regression tests; latest CI pending.

## Measured discovery and provider-mode fence

Campaign-only discovery accepts the server's bounded, quantized current-generation recent minute aggregates without requiring a mature night forecast. Phone-provided aggregate fields are overwritten. Missing minutes are not extrapolated. Explicit provider mode and campaign ID fence delayed requests across provider changes; the normal advisor does not accept the new discovery trigger. Regression tests cover real measured evidence and wrong-provider rejection. No paid request made. CI verification pending.

## Android cadence and portable receipt checkpoint

Fresh typed server status (monotonic freshness, credential-bound) admits a durable local attempt per half-hour slot; ordinary once-per-day consultation behavior resumes only with normal permission. The night-plan worker can admit intensive discovery before a mature night forecast exists, with the server's independent observation qualification. Explicit provider selection and campaign identity fence delayed requests. The consult-2 parser and Room knowledge validator remain the same. Stable receipt identity, atomic consultation/revision commit and no automatic reapplication of cached responses reduce duplicate learning. Cache recoveries are recorded for reconciliation, not silently applied. Ordinary daily report markers are not consumed while intensive mode is active. Android and HTTP regression coverage, real event priority, receipt recovery, daily reviews, independent financial backup and full UI remain to be verified/implemented. No live request or deployment made.

Added receipt evidence preservation (server-derived measured aggregate, phase and cost-estimate flag), atomic duplicate attempt admission, explicit expected-campaign fence for queued discovery, and existing daytime opportunities before regular discovery. Added typed status tests, real Room fake-provider receipt test, and a compact read-only Learning card with elapsed-day/qualified-observation counts and accounted allowance. New receipt terminal states are protected from restore-to-pending regression. **Known baseline synchronization gap:** the existing timestamp-only knowledge watermark may skip equal-timestamp rows at a partial batch boundary; campaign receipt and knowledge synchronization must be hardened and tested before end-to-end acceptance. Cached receipt reconciliation, daily review and completion report are not complete. Latest CI not yet verified.

## Permanent knowledge synchronization hardening (IL-06/12)

Replaced the timestamp-only knowledge watermark with a persisted per-table (timestamp, natural key) cursor. The new cursor namespace replays old knowledge once to repair previously skipped equal-time rows; periodic bounded repair sweeps cover late/backdated records. Operation IDs use a stable writer-specific payload digest rather than a 32-bit key hash. Oversized/refused rows are retained as visible conflicts; only genuinely stale revisions are superseded. Pull-side DB failures now reach the existing retry/quarantine path rather than being swallowed. The server rejects conflicting equal-time revisions and terminal-state regression. Android consultation responses get a strictly newer answer timestamp. Added real Room pagination and server conflict regression fixtures. Periodic sweeps are reconciliation, not an independent off-host backup; full Android/CI verification remains pending.

## Daily review checkpoint (IL-07)

Server now creates immutable, durable snapshots of each completed 24-hour campaign window. Review records explicitly separate expected/paired/per-field sample coverage, sampled load/PV energy and charge/discharge amp-hours (no gap extrapolation), observed battery voltage, synchronized judged-plan comparisons and current revision counts. Missing values remain null. These are point-in-time snapshots, not a utility bill or retrospective causal savings analysis; late synchronization after a snapshot is not silently substituted. Daily Claude analysis uses the existing consult-2 validator, a day-specific deduplication key and separate daily reservation, and only runs for the latest completed day with at least 50% paired coverage and current authority. Android schedules it before routine discovery and retains the receipt through the existing validation/archive path. The read-only enrolled-device reviews endpoint exposes snapshots and validated-format interpretations, including after completion. Day 25/early stop gets local summaries but no paid analysis after expiry. Tests added for sparse evidence, restart, fabricated phone fields and one daily charge. Final-report UI, richer forecast/missed-opportunity/event evidence and full CI verification remain outstanding.

CI correction: restored the existing AI refusal message's explicit budget wording after JVM test WholeHouseHistoryTest.aiRepliesAreValidatedAndRefusalsExplained reported the regression. Minute evidence now has an internal minute-to-row index built during append and replay. Recent qualification, discovery and completed-day summaries use bounded chronological lookup rather than upload order, so hundreds of backfilled rows cannot obscure the current reading. Added a restart/backfill regression test. Prior daily-review tests include this ordering case. No live expenditure. Latest verification pending.
