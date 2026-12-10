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
