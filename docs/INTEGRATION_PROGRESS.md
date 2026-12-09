# Unified development checkpoint — Solar Master v2.0

Owner requested consolidation and one development owner on 9 December 2026.

## Source history
- Common commissioning-safety ancestor: 023ca40dcb77630820e15cfed60511cd5608c8ee
- Architecture parent: a000f43bfd9b6319a267cd114f07d9026474c5ea (28 commits since common ancestor).
- Product parent: 2412575346a1897a9f9842379de3858af31153f3 (37 commits since common ancestor).
- dev and main are already ancestors of the common ancestor. The screenshots branch has separate history and contains only six PNG captures; it is retained as an archive, not mixed into application source.
- Two-parent merge on chatgpt/integration. No source branch deletion, no change to dev/main and no release. Future work starts here.

## Eight overlapping files reconciled
- Gradle: retain product OCR/Room and architecture QR.
- API: strict observation parsing plus architecture vendor guard.
- Weather: immutable archive, product forecast models, authority checks and vendor guard per request.
- Bill and maintenance DAO: retain identity/service/digest behavior and add shared read queries.
- Background: retain master-gated architecture workers, maintenance-first reports and master-only local reminder delivery.
- Dashboard: retain pairing/onboarding, shared intents, switching request controls and product measured energy layout. Simulated mode is explicitly not physical breaker state. Remembered membership never becomes an independent local mode.
- Requirements: preserve product tracker and architecture evidence pointers.

Additional reconciliation: product intelligence uses remembered membership and stricter recent active healthy status checks; secondary live feed does not generate duplicate alerts and clears failed reading; optional raw alert quality travels in StatusJson; absent AC-known cannot default true. Added regression for quality metadata round trip, invalid numeric and missing AC fields. Combined CI now includes Node, JVM, lint/APK and emulator tests (including OCR/migration, product UI and real Node/Room cases). Product screenshots collected as artifacts. Existing test assertions retained.

## Gates still open
This is a merge checkpoint, not full acceptance. Independent authority findings in INDEPENDENT_ARCHITECTURE_AUDIT.md remain open, particularly cached collector authority, uncertain standalone exit and remote dispatch race. Do not enable real switching. NoActuator remains the production implementation. No paid API, production deployment, release or main/dev update. Product intelligence transport/durable minute history, equipment/account registry synchronization, secondary controls, real TLS and partition tests, performance profiling, tariff and commissioning remain unfinished. The two source heads' CI does not certify this merge; only exact combined CI can establish its tested scope.
