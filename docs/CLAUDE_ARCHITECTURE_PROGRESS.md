# Claude architecture progress

Branch: `claude/shared-architecture` (from `023ca40`). Exclusive to this work; ChatGPT's `chatgpt/product-features` is not touched.

Rules kept: no purchase or deployment, no real API spend, no equipment operation, no live actuation (commissioning gate unchanged), no merge into main/dev, no release.

This file is updated with each verified step. Status words: **done** (code, tests and CI), **partial**, **open**.

## Steps
### 1. Server: shared log, pairing, exclusivity — done on the server (96 server tests pass locally)
- `server/shared.js` rewritten: full-fidelity rows (`meter.row`, `bill.record`, `maint.row`, `day.row`, `pref.set`, `grid.switch`) keep source, meter-selection generation, quality, uncertainty, billing dates and original values; legacy narrow types remain valid.
- Command requests are separate steps: `request.submit` (any phone) -> `authorize`/`execute`/`readback`/`confirm` (master only, generation-bound). Requests lapse (unclaimed 5 min, authorized-not-executed 60 s); a changed controller generation abandons authorized requests and turns executing ones / open command leases into UNCONFIRMED (needs review). No stale approval can execute.
- Journal: limit raised to 200,000 retained events with checkpoint + atomic-rename compaction (at 100,000 events). Compaction keeps active-period meter history (40 days before the latest billing anchor, at least 120 days), the last observation before the cut for continuity, the latest upserts, bills, maintenance, open work; refuses observations older than the per-meter floor. Recovery validates ascending revisions before the checkpoint and consecutive after.
- `server/pairing.js`: 128-bit single-use codes, 5-minute TTL, hashed in memory, 10 failed redemptions per minute lock, max 4 outstanding; created by the owner session or the healthy master; owner can create a replace-code for re-enrollment (old credential dies). Link form `solarmaster://pair?s=<origin>&c=<code>`.
- Vendor polling is exclusive: host polls only when it has `SOLAR_API_KEY` and no fresh master telemetry (5 min). `SOLAR_API_KEY` is now optional on the host.
- Device body limit 16 KB on shared routes.
- CI now runs `shared.test.js`, `lifecycle.test.js`, `pairing.test.js` (previously `shared.test.js` was not run by CI).
- Provisioning: the host's vendor key, OpenAI key and passcode hash are environment variables of the host, supplied from GitHub Secrets at deploy time. Nothing is embedded in the APK or repository. No deployment has been done.

### 2. Android integration — done for sync, pairing, requests, timeline; limitations below
CI evidence: commit 2065e05, run 48200931734 green (Node server suites, Android unit tests with `RealServerTest` skipped=0, emulator job). Earlier green runs: 48199813640, 48199894775 (1160d1a). The commit after that (shared inverter changes, revoke test) was not checked on its own; the run above covers it. No commit on this branch is claimed green without its own run.
- Sync engine (`SharedSyncEngine`, `RoomSyncStore`): push-then-pull, durable op IDs with per-install nonce, portable meter generation (selection time), deferred rows keep the cursor, permanent refusals reported as conflicts, transient errors stop the round. Day totals are pushed only by the master. Shared preferences use an allowlist and never carry secrets.
- Pairing: `solarmaster://pair` deep link and short-lived single-use code; non-sensitive default server in app config; Add phone / Manage phones screens; owner "replace" code for re-enrollment.
- Master vs secondary: only the master runs autonomous work (Engine, Tuner, AI worker gating) and pushes telemetry; secondaries show master status and need no inverter, Tuya or OpenAI key. Vendor polling by the host only when no fresh master telemetry.
- Requests: any phone submits Auto / Keep ON / Keep OFF or a grid request; only the master authorizes/executes/reads back/confirms. Without a commissioned actuator the master refuses with `not_commissioned` (`NoActuator`); there is no breaker-write code.
- Activity: Switching timeline (actual switching only, never simulated), Changes ("From all phones"), Phones.
- Real-server tests (`RealServerTest`, 8 tests against the Node server over HTTP): two-phone sharing, convergence without double counting, master-only readings and reinstall recovery, refusal while not commissioned, enabled-breaker flow with a test actuator, authority change mid-command, day totals, and server outage + restart (no loss, no repeat, retry of the same op ID answered idempotently).

Remaining limitations
- No QR image is drawn; the link/code is shown as text.
- Reinstall needs an owner recovery code (credential is in encrypted prefs, backup disabled); settings and history then re-download.
- Master hand-over nonce is typed between phones.
- No real breaker actuator; commissioning gate unchanged.
- Inverter-setting writes from a secondary are not supported (no key).
- Notification sharing not implemented; phone clock skew affects telemetry age.
- No deployment, TLS hosting or GitHub Secrets provisioning done (documentation only). No real-phone partition tests.
- `BatteryIntelligence.kt`, `SolarForecast.kt` and their tests were not touched.


## Audit response (2026-12-09)
See `docs/CLAUDE_AUDIT_RESPONSE.md` for per-finding status and CI evidence (commit 51c0758, run 48213016742).
