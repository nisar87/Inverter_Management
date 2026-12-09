# Solar Master v2.0 — final integration

Owner approved the lead's consolidation recommendation on 10 December 2026.

## Pinned source checkpoints

- Previous integration baseline: 73cf870ad5299a559f9b224a24c0b2381314b509.
- Shared architecture: 81728e9b2c9f3f6156f470408d698ef2c848ced2 (build, server/JVM and emulator passed 48423783301).
- Product features: 9bcf560d5afe596c0d9703c827b4e0df219c46ce (APK 48339958102 and product OCR/database 48339958155 passed).
- Product quality: 5a050c53cc128a12d81eb6b58b4fe7280403dff9 (APK 48420212493, device 48420212498, scope 48420212577 passed). Lint task success is not proof of a clean lint report; see quality handover.

## Reconciliation

Create a new branch chatgpt/v2-final-integration from the previous integrated tree, retaining all four parent histories. Apply only the architecture delta from a000f43, product delta from 2412575, and quality delta from 2412575. Keep original branches intact. Reconcile direct Engine overlap and prior integration-specific edits, including Room history/schema, strict status parsing, weather archive and authority, viewer solar screen, telemetry regression tests and combined test runner. Use latest stricter architecture status models/decoder/vendor parsing rather than older transitional parsing. Preserve product weather calibration/demand/grid/audit and the previous integration's DB migration. Recovery receives only local observations under matching current membership, credential session, generation and load source. No change to actuator or physical limits. Enable full server and emulator verification on the new branch. Quality-only ownership workflows retain their original scope. Requirement tracker retains historical evidence and B03.

## Acceptance gates

- Exact combined CI must pass; inspect actual lint findings rather than only task success. No claims of full integration until checked.
- Complete real linked-account confirmation, reviewed billing terms and the tariff adapter, shared forecast publication/retrieval and withdrawal, UI and multi-phone device tests. Existing architecture bridges do not enable live pricing by themselves.
- Audit original requirements against combined code, close remaining architecture and intelligence gaps, test upgrade/rollback recovery, actual TalkBack and performance, and validate evidence across two phones with real HTTPS.
- Independent quality branch stays frozen; request independent review of integrated diffs and test evidence. Only the lead modifies the integration branch unless scope explicitly reassigned.
- No main/dev update, release, deployment, paid API use, actual hardware changes or commissioned physical automation implied. NoActuator remains. Battery recovery is advisory only; no unverified electrical settings.

## Combined test correction
- First combined run 48427609843: server suite passed, 597 JVM tests executed with 1 failing legacy expectation (`SharedStateTest.optionalWarningQualitySurvivesTransportWithoutInventingAcKnown`). The current strict decoder correctly rejects absent acKnown and malformed values; do not restore the permissive intermediate decoder. Test retains optional warning metadata/explicit false assertions and expects malformed inputs to fail. Emulator compilation succeeded, execution pending at inspection.
- Addressed the two protected lint findings from the quality handover: reactive Engine status collection in Root and corrected indentation in ForecastAuditRepository. Actual new lint XML must be checked. BillIdentityRepository.standalone now also respects the durable membership tombstone, preventing a disconnected member from allocating private bill slots as standalone. No new physical operations. Exact corrected CI pending.

## Integrated financial calculation and shared presentation
- Initial integrated emulator run 48427609843 ultimately passed; corrected run 48428794557 passed server/JVM stages. Its emulator job failed before test execution resolving com.google.zxing:core:3.5.3 due to Maven Central HTTP 429. No assertion failure implied. Final corrected APK/lint status must be checked separately.
- AuthoritativeBillPricing now maps only VerifiedBillingInput into the existing quality MeterBillForecast engine. Explicit account/source/meter, billing window, A-1 non-ToU supply, assumed classification and exact confirmed catalog version; no default or invented classification, no price arithmetic duplicated. The verified usage range is preserved in the wire result. This is a baseline historical-usage scenario, not weather-adjusted pricing or total payable.
- LinkedFinanceCoordinator uses the existing shared-ledger round after its single-flight lock releases. Only the current master with a durable private proof and actual registered identity may attempt publication; unsuccessful or incomplete rounds do not create a forecast. Prior potentially live results are withdrawn when authority permits; lost authority or process restart relies on the server fence and expiry. No new worker, vendor request, provider fee or physical command. Network publication remains subject to both local evidence and server revalidation.
- Both linked roles read the same server snapshot while viewing bills. UI checks the session, authority, meter and expiry, refreshes on the bill screen at a bounded interval, and never calculates a viewer tariff or fills unknown fixed charges. Failed pulls return no forecast. A read receipt is a bounded last-verified estimate rather than instantaneous proof against changes occurring between pulls.
- Added three pure adapter JVM cases (actual tariff amounts, unknown/fail-closed assumptions, stale/uncertain/unsupported range) and one shared finance Compose fixture. Exact new CI pending. Newly linked/unregistered account setup, initial server binding, owner-confirmed billing terms, rebind/recovery, two-phone end-to-end publication tests, and durable historical/forecast evidence remain open; existing private proof required before automatic publishing can occur. Do not advertise financial operation as commissioned. Original branches frozen; integration branch only.
