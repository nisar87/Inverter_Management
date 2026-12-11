# Architecture ownership transfer — 9 December 2026

Owner confirmed that Claude will no longer develop Solar Master. There are now two active development threads. The current lead ChatGPT thread inherits all outstanding architecture tasks as well as its product-intelligence, audit and integration responsibilities. The second ChatGPT thread owns product quality and financial intelligence only.

| Branch | Owner / purpose |
|---|---|
| `chatgpt/shared-architecture` | Lead ChatGPT: continuation of server, authority, sync, durable history and shared snapshots |
| `chatgpt/product-features` | Same lead ChatGPT: independent product intelligence, adaptive simulation, audit and integration coordination |
| `chatgpt/product-quality` | Second ChatGPT thread: scoped presentation, finance, Android measurement and QA |
| `claude/shared-architecture` | Historical checkpoint, leave unchanged at a000f43bfd9b6319a267cd114f07d9026474c5ea |

Architecture baseline: a000f43bfd9b6319a267cd114f07d9026474c5ea, verified build and emulator run 48213748528. Earlier code checkpoint 51c0758, run 48213016742. Read the inherited CLAUDE_AUDIT_RESPONSE.md and the latest independent audit on the product branch; Claude's claimed closures do not supersede the independent follow-up findings. Product checkpoint 2412575346a1897a9f9842379de3858af31153f3 passed run 48214372514; later run 48215314239 encountered Maven HTTP 429 before tests could run. Distinguish infrastructure failure from source defects.

The new architecture branch is a continuation, not a rewrite or merge. Its CI emulator job must still execute the inherited real Node/Room and authority regression tests. Preserve every existing test and safety gate. The frozen product-quality fork remains 2412575346a1897a9f9842379de3858af31153f3. Follow its exact presentation/finance allowlist and avoid those paths on both lead branches; any required protected-path or signature change is a coordinated integration request, not a parallel edit.

## Lead's ordered remaining work

1. Reopen ARCH-01/02/03/05: fail-closed fresh authority/collector lease, membership exit under uncertainty, conservative grant lifetime, remote generation and intent fencing, deterministic adverse transfer/partition/revocation tests. NoActuator remains enabled; a server grant alone is not proof of physical write isolation.
2. ARCH-07/11: durable selection identity/ordering, ambiguous physical meter confirmation, strict typed nullable live status and per-field evidence, source/receipt freshness, installation/generation-scoped snapshots.
3. ARCH-12/13: credential ownership/provisioning races, durable shared minute history/rollups, typed bounded shared product evidence, report/notification deduplication, real HTTPS and heartbeat-under-backfill tests; preserve already-verified transactional Room/sync behavior.
4. Complete remaining independent product intelligence (adaptive simulated decisions, evidence review, AI advisory and private-history/fallback tasks within existing authorization). Quality thread retains finance and presentation ownership.
5. After both streams are verified, reconcile all code on a separately approved integration branch, including the Room versions, authority gates, synchronization, product snapshots, alerts and UI adapters; test the same exact combined SHA. Do not merge to main/dev, reuse/reset an existing integration branch, deploy or release without approval.
6. Audit original master requirements and actual CI/Android evidence. Live switching, real vendor commissioning, paid-service activation, TLS hosting and owner acceptance remain separate gates. Lead is now both developer and reviewer; distinguish self-review and automated evidence from genuinely independent external review.

Quality work continues unchanged on its own branch, with the same scope guard and separate progress file. No third active developer. No branch has been merged, no operational settings have changed, and no hardware or paid services have been activated by this transfer.
