# Checkpoint 2 report: Checkpoint 1 corrective findings (CP1-01 to CP1-08)

Branch `chatgpt/v2-final-integration`, from `41c5a5d` (Checkpoint 1) to `db015a5`.

Commits:

| Commit | What it changes |
|---|---|
| `5f7153e` | Cross-controller command recovery and session-bound inverter command lifecycle |
| `e08527a` | Instrumentation tests use the session-bound command API |
| `1e70542` | Deterministic fix for the intermittent authority test; lint gate and warning triage |
| `6d52fbe` | Idempotent, bounded and recoverable history imports |
| `632f7ff` | Clock-independent provider budget and installation-wide cooldowns |
| `9d0ad35` | Scope-bound breaker evidence, fresh unresolved checks, reserve and runway interlocks |
| `3320ab0` | Equipment-bound daily totals and models, shared range confirmation, schema history |
| `9c26fc0` | Quiesce every background sync in tests; replays state their settled-start assumption |
| `1d5c7a1` | Import Room's `Delete` annotation |
| `db015a5` | Authoritative billing account identity, explicit replacement, bill authority and status |

The project's safety constraints still hold:
- no live vendor, Tuya, AI or paid API was used;
- nothing was deployed, released or commissioned;
- no equipment was operated, and `NoActuator` with simulation-only operation is unchanged;
- no history was rewritten, and nothing was merged to `main` or `dev`;
- no private bills, telemetry, identifiers or secrets were committed.

## Verification evidence (CI run 48452715187 at `1d5c7a1`, all jobs green)

| Check | Result |
|---|---|
| Server (Node) | 166 / 166 |
| JVM unit tests | 695 / 695 (88 suites) |
| Emulator, main | 73 / 73 |
| Emulator, isolated Room↔Node | 8 / 8 |
| Lint | 0 errors or fatal issues. 26 warnings, all listed with a decision in `scripts/lint_baseline.tsv`; any new warning fails CI |
| Schema history | Versions 1 to 14 rebuilt from the migration steps and checked in CI |
| Room schemas | v11 to v14 committed, extracted from CI |

At `db015a5` the server passes 167 / 167 locally; its CI run is in progress when this report is written.

## Findings

**CP1-01: implemented.** The current controller may review an uncertain write begun by a lost controller. Only the phone that began a command may finish it.
- The review keeps the original requester, the operation identity and the equipment the write was aimed at.
- A viewer, a revoked phone or a stale generation is refused.
- A review aimed at replacement equipment is refused (`equipment_changed`).
- Defect found while fixing this: compaction could drop a review's evidence early. Commands now keep a state timestamp.
- Tests: server `command-recovery` (7); `RealServerTest` cross-controller review through the real client and server.

**CP1-02: implemented.** `CommandRunner` is the production command door, built with injectable ports.
- One captured session binds every step: lease, durable record, send, read-back, result, review and recovery. The session holds the installation, credential, sync epoch, controller generation, scope and equipment identity.
- A change before sending is recorded as NOT_SENT. A change after sending stays uncertain and is not published under another authority.
- Room 13→14 adds `equipmentId` to each operation.
- Tests: `CommandRunnerTest` (13), run through the production door with fakes.

**CP1-03: implemented.**
- `BreakerRecord` replaces the in-memory change tracking.
  - It is bound to the installation membership and the breaker identity.
  - Observation is continuous only while readings arrive at most 180 s apart on a clock that moves forward.
  - A change seen across a gap counts as happening now.
  - The open cause is UNKNOWN across any gap, restart or scope change.
- An unknown time since the last change, or an unknown transition count, holds (`DWELL_UNKNOWN`, `TRANSITION_STATE_UNKNOWN`). Dwell needs 10 minutes of coverage and the transition count needs an hour.
- At the moment of use, the executor reads unresolved requests again; if that read fails, the state is unknown and the command holds. The simulation's unresolved evidence is bound to the current controller generation and is at most 15 s old.
- The simulation and manual requests share one evidence function that reads authority and instruction live. The simulation previously assumed both.
- Opening the breaker, manual or automatic, needs:
  - the reserve's lower bound at or above the requirement;
  - a battery runway of at least 120 minutes at the observed load (`RESERVE_*`, `RUNWAY_*`).
- Replays now state their settled-start assumption explicitly.
- Tests: `BreakerRecordTest` (7); `CommandInterlocksTest` (+3).

**CP1-04: implemented.**
- **Shared equipment identity.** `equipment.epoch` is written by the controller only: `initial` once, `replacement` only after an identity exists.
  - The equipment book is reconciled first and durably.
  - A stale pointer to earlier equipment admits nothing.
  - An identity change starts a new configuration generation, so every derived cache is rebuilt. The battery model key includes the identity, and decisions record the equipment they concerned.
- **Daily totals.** A day is tagged with the inverter identity only if it falls on or after the day that identity began.
  - Back-filled earlier days stay untagged.
  - The tag travels with the shared day.
  - Forecasts, the tuner and AI evidence use only current-equipment or confirmed days. Bill accounting still counts every measured day.
- **Equal-priority readings for one instant.** Identical readings count as one; different ones are left out.
- **Owner confirmation.** The owner confirms a date range.
  - It is one shared fact (`history.confirm`), accepted only for the current equipment and applied identically on every phone.
  - Readings that agree move to a verified source; minutes where sources disagree stay unconfirmed.
- **Event kinds.** Rotation (a new provisional source), transfer (no identity change), replacement (a new identity) and a new installation (a new scope) are handled separately.
- **Schema and migrations.**
  - The schema history 1–14 is rebuilt from the migration steps, because versions 1–8 predate the repository.
  - Migration failure tests run on a real database:
    - a step that fails halfway rolls back, keeping the version and the data;
    - a database from a newer app is left unchanged;
    - a version with no migration path fails instead of starting empty.
  - CI refuses any destructive migration fallback.
- Tests: `DayBindingTest` (5), `RangeConfirmationTest` (2), `MigrationFailureTest` (3), server (1).

**CP1-05: implemented.** An import's identity is the digest of its readings within the current equipment epoch.
- The same file imported again adds nothing, and an interrupted import completes when the file is imported again.
- At most one imported reading is kept per minute and epoch. Different values for the same minute are counted as conflicts and left out.
- Imports are bounded to a year of minutes and 96 MB.
- Tests: `ImportPlanTest` (6).

**CP1-06: implemented.**
- **Phone.** Elapsed time is always a lower bound taken from the monotonic clock plus a persisted progress mark, and no stamps are stored as wall times.
  - After a reboot, only the time since boot is credited.
  - The wall clock can only lengthen a pause, and only within the pause's own length.
- **Installation.** A provider cooldown is journaled (`provider.cooldown`).
  - Only the controller records it; the host collector records its own.
  - The server enforces it on its monotonic clock.
  - It survives a restart, crediting at most the recorded duration.
- **Recording and the host collector.**
  - The phone records a cooldown at once and retries the exact payload.
  - The host collector honours the installation cooldown and handles 429 with the same bounded Retry-After.
  - The 90 s quiet period is separate from cooldowns and does not replace them.
- Tests: `provider-cooldown` (5); `ProviderDataQualityTest` (+3).

**CP1-07: partly done.**
- **Account digest.** Server bindings carry an opaque account digest, salted with the installation's billing stream. Any controller can match a bill to its slot without another phone's table and without re-entering identifiers.
- **Binding rules.**
  - A bound slot is never re-bound (`slot_bound`).
  - One account never occupies both meters.
  - A legacy binding can be identified only by a phone that holds its identity.
  - Replacement is explicit and names the exact predecessor. The local identity is swapped in one transaction, only after the server has recorded it.
- **Bill authority.** Each bill records the authority that confirmed it and is uploaded only under that authority. A bill from an earlier controller, or from before the phone joined, waits for the owner's review.
- **Status.** Each bill shows one of four states: recorded for every phone, waiting, rejected with a reason, or held for review. A lost acknowledgement is recovered by retrying the same operation id.
- **Remaining:**
  - an end-to-end Room↔Node test of a new master;
  - a review of anchor reconciliation and invoice reconciliation against the new identity rules.

**CP1-08: implemented.** Two mechanisms caused the intermittent failure; tests reproduce both deterministically.
1. **Production loops.** `App.onCreate` starts them inside the instrumentation process. A loop tick between the clock step and the assertion renewed the lease.
2. **Scheduled workers.** They also call `sync()`, which withdraws the lease while it runs (fail-closed), so an overlap read "not allowed". A test reproduces this with latches and no sleeps.

The fix and the CI gate:
- Every background caller now goes through `backgroundSync()`, which is checked under the sync lock. `stopLoop()` quiesces the loops and drains any sync in flight.
- The lint gate fails CI on any error or fatal issue, or on any warning not in the triaged baseline.
- Two security-relevant warnings were fixed: the exported boot receiver now ignores foreign actions, and the Android 12+ backup and transfer extraction rules exclude everything.

## Next, in order

1. CP1-07 remainder.
2. Secure local HTTPS with the eleven approved amendments.
3. Shared alerts and evidence.
4. A unified intelligence engine.
5. Adaptive recovery and budget exceptions.
6. Tariffs from authoritative evidence.
7. AI and import fallback.
8. Encrypted backup and performance.
9. UI and accessibility.
10. The full requirements audit.
11. The final APK, built only once everything is resolved.

`docs/AUDIT_TRACEABILITY.md` lists every finding with its evidence.
