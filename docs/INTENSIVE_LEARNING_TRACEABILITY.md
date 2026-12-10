# Intensive learning traceability — development in progress

Baseline: `399333f285297143d77bbb65ad27ae9dbb989c04`, accepted CI run [48661630545](https://github.com/nisar87/Inverter_Management/actions/runs/48661630545).
Branch: `chatgpt/intensive-learning`. No live API calls, no production credentials, no actuation, no signing or deployment authorization.

| Requirement | Current evidence | Remaining |
|---|---|---|
| IL-01 | `server/ai-claude.js`, fake-fetch tests; existing validators retained | Secure configuration/vault, actual cost reconciliation, provenance wiring, account/model verification, production routing |
| IL-02 | Not implemented | Installation-scoped durable 25-day state, qualified telemetry, restart and recovery |
| IL-03 | Existing server consultation sanitizer and evidence deduplication inspected | Campaign scheduling, priority, authority fencing and persistent high-frequency deduplication |
| IL-04 | Not implemented | Five adaptive phases |
| IL-05 | Existing trigger and evidence allowlists inspected | Qualified new opportunities, production event integration |
| IL-06 | Existing consult-2 response validator inspected | End-to-end preservation and replay validation of Claude results |
| IL-07 | Not implemented | Comprehensive qualified daily review and archival |
| IL-08 | Existing monthly budget and durable journal inspected | Separate total campaign allowance, reservations, uncertain outcomes and expiration, pricing reconciliation |
| IL-09 | Not implemented | Durable completion and independently authorized OpenAI/local fallback |
| IL-10 | No control routes changed; adapter has no tools | Full production-path electrical safety verification |
| IL-11 | Not implemented | Learning view, campaign progress and report |
| IL-12 | New adapter fixtures; branch-specific device CI gate | Execute and independently review full suites; remaining failure scenarios |

Official API references reviewed 2026-12-11:
- https://platform.claude.com/docs/en/build-with-claude/structured-outputs
- https://platform.claude.com/docs/en/api/http/messages
- https://platform.claude.com/docs/en/api/errors
- https://platform.claude.com/docs/en/api/rate-limits
- https://platform.claude.com/docs/en/about-claude/pricing

The existing consult-2 open values object is incompatible with Anthropic's structured output requirements. The adapter transforms it to closed alternatives derived from the existing PRINCIPLES definitions. Original numeric and text limits are enforced by the existing parser, not relaxed. No provider-side tools or automatic request retries. Transformed schema overhead and unexpected cache pricing need conservative reservation and settlement before enabling a live call. Actual available credit and expiration remain unverified and need owner confirmation.
