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

### 2. Android integration — open
