# ChatGPT product-feature branch

Base: 023ca40dcb77630820e15cfed60511cd5608c8ee. Parallel ownership: independent feature models and screens; Claude owns server, pairing, shared-state sync and command arbitration.

## Package 1 — Nighttime demand and battery feasibility

- New pure Kotlin nighttime model learns completed sunset-to-next-sunrise windows in the installation timezone from up to 28 nights. Requires seven qualified nights, 95% adjacent-sample coverage and at most five missing intervals in a run.
- Half-hour historical scenarios use at least five nights per slot. Sparse edge slots fall back to the whole-night distribution, with fallback minutes shown explicitly.
- Battery scenario compares inverter-output AC demand against estimated usable energy above the owner's existing reserve. No required charge is clamped at 100%; insufficient nominal capacity is a distinct warning. Capacity/efficiency factors are explicit engineering assumptions, not measured health or manufacturer-certified limits.
- Battery refresh calculates and caches the advisory profile (no new worker, external calls or API spend); Battery screen shows a compact summary with expandable assumptions and quality information.
- Local standalone Kotlin smoke checks passed, including a private historical replay. Raw owner telemetry is excluded from Git.
- Eight new unit-test methods cover time-zone independence, incomplete data, duplicates, invalid values, gaps, per-slot learning and battery feasibility.
- CI pending for the branch commit.

### Integration contract / remaining limits

The current telemetry schema has provenance labels rather than installation identities. This package does not authorize physical commands, change charging settings or replace the existing simulation policy. The shared architecture should carry the advisory NightPlan snapshot from the master and suppress independent viewer refreshes. Installation-bound historical migration and future policy integration remain open. The UI intentionally does not present this legacy-history model as a guaranteed runtime or safety interlock.

No host deployment, paid API call, physical actuation, main-branch merge or release.
