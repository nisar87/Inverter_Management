# Solar Master v2.0 — intensive learning integration handover

**Status: implementation checkpoint, not production acceptance.**

- Development branch: `chatgpt/intensive-learning`
- Reviewed implementation: [a80314d](https://github.com/nisar87/Inverter_Management/commit/a80314d43e4191325e44ca7ab874afa8da93d514)
- Original shared base: `399333f285297143d77bbb65ad27ae9dbb989c04`
- Lead integration head inspected: `a6e845391908e72d90359f49de33455844b6658e`
- Date: 2026-12-11
- Actual Claude/OpenAI calls from this development: none; tests use fixtures. No real credit balance, provider invoices, cloud archive, physical device or production deployment was verified.

## 1. Delivered behavior and remaining gates

| Requirement | Delivered | Acceptance still required |
|---|---|---|
| IL-01 | Server-only Claude adapter, structured advisory responses, bounded requests, reviewed model/rate allowlist, actual reported token accounting and conservative reservations. | Owner verifies provider access, pricing and eligible API credit; integrated configuration/redaction test. |
| IL-02 | Explicit one-time owner authorization, installation and stream binding, first qualified observation starts the 25-day interval, credit expiry and durable terminal state. | Owner commissioning and current-head device acceptance. |
| IL-03 | Half-hour opportunities, event and daily lanes, one in-flight reservation, authority and freshness checks, durable deduplication, bounded receipt recovery. | Full Android scheduler/authority/restart acceptance. |
| IL-04 | Five five-day phase prompts; scoped observed context, forecast estimates and conditional financial projection; phase-sensitive consultation fingerprints. | Independent review of phase completeness and the relevance of recommendations from a qualified installation. |
| IL-05 | Server-qualified grid return/loss, demand step, battery voltage decline, PV drop, prospective demand overrun/solar shortfall, continued discharge after grid return. Other existing triggers remain ordinary advisory opportunities. | Further meter/efficiency/knowledge-drift priority qualification only where defensible observed evidence exists; no artificial events to consume allowance. |
| IL-06 | Permanent Room consultation and principle history, receipt recovery, equipment/installation isolation, same-database provider handoff, immutable revision checks and read-only recovery conflict preview. | Current-head Room tests, archive round trip on device; owner review of ambiguous old natural keys before any migration. |
| IL-07 | Completed 24-hour evidence snapshots, coverage and optional AI interpretation; original prospective plan retained across compaction until its comparison period expires. | Device/report coverage and late-measurement review. Snapshot values are not inferred whole-house totals. |
| IL-08 | Lifetime allowance and safety margin, uncertain-charge accounting, encrypted financial checkpoint and resumable off-host copy, authenticated archive inspection and archive-only restore. | Owner-authorized actual Drive transfer/restore and independent provider reconciliation after state loss. |
| IL-09 | Terminal report and separately authorized OpenAI routing only after known accounting; otherwise local intelligence. Validated principles persist independently of provider. | Integrated routing/Room device tests. No paid transition authorized by development. |
| IL-10 | AI remains advisory; original planner, validation, authority and electrical control protections remain in force. | Integrated safety regression and separate authorized commissioning. |
| IL-11 | Owner setup, campaign progress, report/backup status, scoped knowledge view and conflict preview. | Device UX/accessibility and recovery screen acceptance. |
| IL-12 | Fake-provider, server, journal, security, JVM, Room and instrumentation fixtures; clock-driven sparse 25-day simulation. | Current-head full CI, device execution, independent integration review and real owner-controlled backup drill. |

## 2. Branch integration

Read-only GitHub comparison of the implementation head and the lead head reported 37 commits ahead, 6 behind, with the original shared base unchanged. Only two paths are modified on both sides:

- `.github/workflows/build.yml`: intensive-learning adds an Android device-test branch condition. The lead has changes later in the release verification/publishing workflow. Preserve the lead's release protection and verification changes and the intensive-learning device-test condition wherever needed. Do not enable publishing for a development branch.
- `scripts/secret_scan_allow.txt`: both heads contain the same narrow historical false-positive fingerprint with different explanatory comments. Retain exactly one entry for that existing fixture; do not expand the allowlist to make a scan pass.

This is a changed-path comparison, not proof of a conflict-free merge, successful build, or runtime compatibility. The lead maintainer should recheck both heads before integration. Do not merge into main, publish or deploy as part of this handover. No other branch was modified by this work.

## 3. Configuration and safety

See [INTENSIVE_LEARNING_SETUP.md](INTENSIVE_LEARNING_SETUP.md). The production runtime uses the existing server vault and typed history, with a private dedicated campaign journal, prefix witness and authenticated encrypted checkpoint. Server environment names: `ANTHROPIC_API_KEY`, `CLAUDE_MODEL`, `CLAUDE_INPUT_USD_PER_MTOK`, `CLAUDE_OUTPUT_USD_PER_MTOK`, optional `INTENSIVE_LEDGER_FILE`, explicit `INTENSIVE_LIVE_ENABLED`. No key belongs in source, APK, chat, diagnostics or a public build. Do not restore the enable flag from a vault. Keep all live credentials and services off during testing.

The reviewed reservation is based on the documented context window at a conservative maximum input rate plus bounded output. A 30-minute opportunity is not a promise of a paid request: missing evidence, repeated facts, expiry, cooldown or insufficient safe reservation can suppress dispatch. The application cannot independently prove provider credit eligibility or prevent billing at the provider. An API subscription is not assumed to be an API credit balance. Verify actual eligible credit and expiry, and credit-only isolation, before authorizing. The app may leave part of the allowance unused to remain safe.

The server's event thresholds, coverage limits, and six-hour backup interval are development defaults, not electrical limits. Do not treat measured samples, forecast discrepancies, conditional charges or simulated strategies as evidence of a verified bill, capacity, failure, savings or a safe switching action.

## 4. Recovery and reconciliation

- A paid reply is journaled with its provider, model, cost/usage and validation hold where applicable. Room uses canonical receipt keys and existing deterministic validation. Uncertain dispatches retain their reservations; never automatically retry a paid request with unknown outcome.
- Only the active controller can obtain and upload the encrypted financial checkpoint. Existing owner-authorized Drive service is reused. A verified copy requires complete local SHA-256 and cloud size/checksum verification. Retain older copies.
- The offline inspection and restore utilities authenticate the envelope, logical installation and historical journal. Restoration permanently marks the ledger archive-only and creates a separate hold. A valid backup can omit later charges; a fresh journal cannot replace lost spending history.
- Knowledge synchronization and archive restore preserve original revision identity. A conflicting recovery preview blocks the restore; a conflict appearing after preview causes transactional rollback. Do not resolve foreign or unbound records by changing installation identity, equipment epochs or revision IDs without independent source review.
- No automatic paid-provider resumption after archive restore or unresolved reservations. Local intelligence remains available. A separate authorized reconciliation design would be necessary for any future paid resumption after complete state loss.

## 5. Verified test evidence (point-in-time inspection)

| Commit/run | Verified result at inspection | Not verified |
|---|---|---|
| 0c3860c / [48687103954](https://github.com/nisar87/Inverter_Management/actions/runs/48687103954) | Server/JVM and instrumentation compilation; sparse 25-day lifecycle and mock provider routing. | Full device execution. |
| 0c7b258 / [48688383512](https://github.com/nisar87/Inverter_Management/actions/runs/48688383512) | Credential scan, server suite, JVM suite and instrumentation compilation. Multi-page financial archive inspection/restore included. | Full device execution and real Drive drill. |
| 88dee99 / [48688583487](https://github.com/nisar87/Inverter_Management/actions/runs/48688583487) | Credential scan, server suite, JVM suite and instrumentation compilation. Unresolved-cost terminal handoff guard included. | Full device execution. |
| db31ece / [48689103057](https://github.com/nisar87/Inverter_Management/actions/runs/48689103057) | Credential scan and server suite. Immutable revision guards included. | JVM and instrumentation still pending at inspection. |
| a80314d / [48689401487](https://github.com/nisar87/Inverter_Management/actions/runs/48689401487) | Credential scan passed. | Server, JVM, full Android instrumentation, recovery-preview and rollback fixtures pending at inspection. |

These are individual observed steps, not a blanket claim that every workflow passed. Recheck the current revision's CI, including emulator-runner exit status, test reports, build/lint and APK credential scan. The integration build must be tested as a distinct combined revision.

## 6. Owner-controlled acceptance sequence

1. Complete current-head automated verification and fix failures. Recheck lead and intensive branch differences. Integrate only through the separately authorized lead workflow, keeping live provider dispatch and electrical actuation disabled.
2. On a disposable server with a separate test installation, use synthetic credentials and mocked providers. Exercise campaign creation, first observation, sparse and qualified daily data, interrupted request, expiry, provider handoff, archive copy and restored-server hold. Do not create a second live controller.
3. Run Android integration on a test device/emulator, verifying the controller and viewer roles, receipt/knowledge replay, source boundaries, stale response rejection, owner setup and Learning view. Verify recovery preview, cancellation, interruption, complete transaction rollback and repeated safe restore.
4. With the owner's explicit approval and an already authorized Drive account, use a synthetic encrypted checkpoint to exercise resumable upload, re-download, checksum, authenticated offline inspection and empty-destination archive-only restore. Confirm private recovery key handling and absence of live dispatch. Do not overwrite the production archive or upload actual personal telemetry during a test.
5. Review eligible provider credit and model/rate information independently. Only after acceptance and owner authorization may the live campaign start from real qualified observation. Do not enable live operation merely because a test passes.

## 7. Sign-off

Implementation is advanced and testable. Production acceptance is **not complete**: the current full Android device suite, combined integration build and real owner-authorized Drive recovery remain open. No actual provider expenditure, deployment, signed publication, physical setting change or main-branch merge occurred in this development. Update the report with fresh evidence rather than assigning an unsupported completion percentage.

For detailed history see [INTENSIVE_LEARNING_TRACEABILITY.md](INTENSIVE_LEARNING_TRACEABILITY.md) and [INTENSIVE_LEARNING_AUDIT.md](INTENSIVE_LEARNING_AUDIT.md).

### Subsequent implementation checkpoint

Added bounded retry for proven pre-dispatch refusals, late-arriving qualified daily evidence and server-advertised daily opportunities, and retrospective phase summaries for the consolidation phase. These changes preserve the original allowance, electrical-control boundaries and immutable history. Inspect current CI before sign-off; no real Drive recovery or live credit verification has been performed.
