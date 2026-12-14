# Solar Master web server (M7)

Production configuration (M05): every credential in one private file, `/etc/solar-master/server.env` (or `SOLAR_ENV_FILE`), chmod 600;
see `../docs/MAINTENANCE_SETUP.md`, `env-file.js`, `solar-master.service`. Credential vault: `vault.js` (same format as the phone).

A small Node.js server (no dependencies) that asks the solar provider for the inverter status once a minute
and shows it on a web page, so extra viewers never add load on the provider's 30-requests-a-minute limit.

Not deployed yet. Do not run it next to the phone app: both would ask the provider for the status and the requests would double. Use it only if the phone is changed to read from it. To run it on any machine with Node 18 or newer:

    node hash.js <passcode of 6 or more characters>      # prints the value for PASSCODE_HASH
    SOLAR_API_KEY=... PASSCODE_HASH=... PORT=8080 node server.js

* The API key is read only from the environment. It is never written to a file or a log.
* The passcode is stored as a salted scrypt hash. Wrong tries lock out like the phone app (5 tries: 1 min, then 5, then 15).
* After a 403 from the provider nothing is sent for 65 minutes.
* Put it behind HTTPS (for example a reverse proxy) before exposing it to the internet.
* The web page is read-only. Changing inverter settings stays in the phone app.

## Optional Solar Intelligence (read-only AI)

Off by default. It explains measurements; it cannot see credentials, identifiers or addresses and has no path to equipment or inverter/breaker settings. Monitoring, metering, forecasting and safety never depend on it.

    AI_ENABLED=1 OPENAI_API_KEY=... AI_MODEL=<model id> \
    AI_INPUT_USD_PER_MTOK=<price> AI_OUTPUT_USD_PER_MTOK=<price> [AI_CAP_MICRO_USD=500000] node server.js

* Every value is required; there is no default model or price. Read the current model and prices from the provider's official pages before setting them.
* The key lives only in the server environment. It is not in the APK, the repository or any response.
* Monthly cap defaults to US$0.50 (500000 micro-dollars, Asia/Karachi calendar month). A worst-case reservation is journaled to `ai-ledger.jsonl` before each call; a timeout or crash keeps the charge. Input tokens are reserved at the UTF-8 byte count plus 128 (an upper bound), then reconciled to reported usage when plausible. The reservation also counts the output schema and 512 tokens of provider overhead. A failed journal write, a damaged ledger or a second process on the same ledger blocks provider requests, as does real usage above the reserved bound (spending is suspended until the owner calls `/api/ai/resume`). `AI_CAP_MICRO_USD=0` disables spending; the configured value is also a ceiling the owner cannot raise past. Weekly reports are keyed by their Monday and accumulated evidence ranges scale with the period. Requests use a JSON-schema structured output, one 30 s deadline over the whole body and a 256 KB response cap; compatibility of a given model is unverified. The ledger is the application's cap, not the provider's balance or invoice.
* One paid attempt per report period (`daily:2026-12-08`). Repeats and requests from other phones are served from the cache or refused, never re-sent.
* Only allowlisted numeric/boolean evidence is forwarded. Output must match a strict schema (no links, bounded length) or it is discarded.
* `GET /api/ai/status`, `POST /api/ai/report {kind, period, evidence}`, `POST /api/ai/cap {capMicroUsd}` all need a signed-in session.
* The provider adapter has only been exercised with a fake `fetch`. The first real call needs your approval and supervision.

## Shared controller authority (multi-phone)

`authority.js` keeps one controller per installation and records the owner's intent (Auto / Keep ON / Keep OFF) for every phone. State is journaled to `authority.jsonl` (`AUTHORITY_FILE`). This host records and fences; it never switches equipment.

* **Identity.** The owner (passcode session) enrolls a phone at `POST /api/authority/enroll` and receives a one-time 256-bit device credential; only its hash is stored. Phones call `/api/device/*` with `X-Device-Token`. The device id is derived from the credential; an id in the request body is ignored. `rotate` and `revoke` (owner only) take effect on the next request.
* The first enrolled phone is the controller; others are viewers that can only submit intent requests. With no valid controller nothing is authorized.
* Control moves by `device/transfer/begin` (current controller) then `device/transfer/accept` (new phone, single-use nonce, 5 min), or by an owner `takeover` with `acknowledged: true` once the controller has been silent for 2 minutes. Takeover is refused during a pending transfer, for a revoked target, after a clock rollback, and after a server restart until the silence can be shown. Revoking either party cancels a pending transfer.
* `device/authorize` allows an automatic action only when the caller is the controller, its generation is current, its last heartbeat is under 30 s old, and its intent generation matches the latest intent. Each change raises the generation.
* Intents carry an operation id. A repeat returns the original result; the same id with different content or a different device is refused, including after restart.
* Keep ON / Keep OFF never expire; only an explicit `AUTO` intent resumes automation.
* **Journal safety.** One process owns the journal (lock file; a dead owner's lock is replaced under a recovery lock, an interrupted recovery fails closed). At startup a torn last line is cut off or terminated before any append, every record is checked against its schema and the state it should follow (otherwise the authority refuses everything), and after any uncertain write (failed fsync, short write) the authority stops until restarted. An unwritable journal answers 503 and changes nothing.
* **Intent.** Each request carries `expectedGen`, the intent generation the phone last saw; a request composed against an older instruction is refused with `stale_generation`.
* **Fencing.** Starting or ending a transfer advances the generation. Freshness uses a monotonic clock, so wall-clock steps neither fake nor destroy a heartbeat. A credential is checked again after the request body arrives.
* **Actuation.** Nothing here switches equipment. Physical dispatch must stay disabled until the command path itself rechecks `device/authorize` immediately before acting and carries the generation to the actuator.
* Open limits: no TLS here yet (the Android client accepts only `https://` origins, so a local trust design is still required), and fencing only binds actors that consult this host. A phone that was never enrolled, or that was reinstalled and holds vendor credentials, is not fenced by this host. The Android client does use these `/api/device/*` routes.

## Shared minute evidence (development)

The new `minute-history.js` journal is separate from the shared command/meter log. `MINUTE_HISTORY_FILE` defaults to `server/minute-history.jsonl`; keep it on a private durable volume, out of version control and public backups. New stream identity is generated once and persisted. Authenticated enrolled phones can page records; only a healthy current-generation master can append. `GET /api/device/history?after=0&limit=120` discovers the stream; subsequent requests include its `streamId` and the previous `upTo`. `POST /api/device/history/batch` accepts `streamId`, `generation`, and up to 60 ascending typed samples. The host assigns revision, receipt time, device and generation. Revision order is arrival order, not measurement time. Exact minute retries are idempotent, conflicting values refuse the whole batch. Missing measurements are explicit null.

Initial limits: 120-day eligible backfill, 200,000 retained minute records or 96 MiB journal, whichever is reached first; no automatic deletion. At capacity writes stop with history_full, preserving existing measurements. One process lock, bounded pages, batch fsync, checksum and startup validation; incomplete tail recovery follows the existing journal helper. A checksum is not authentication. New equipment/source epochs, automatic retention, phone outbox/inbox and actual deployment are not yet implemented; do not start collecting private data solely because these routes exist.

## Live page reader (read only)
`live-page.js` reads Smart Solar's public status page data address about every 10 seconds (the account-key poller keeps running once a minute as the backup).
- The private page id is in `/var/lib/solar-master/live-page-id` (never in the repository). Set `LIVE_PAGE=0` to switch the reader off.
- Where each number sits on the page is a small mapping (`live-page-map.json` in the state folder; built-in default otherwise). Safe ranges are fixed in the program.
- If the page changes and readings stop making sense, the server may ask Claude for a new mapping (at most 3 a day). It is used only if it passes the safe ranges AND agrees with the account-key reading. The previous mapping is kept as `.prev`; every attempt is logged in `live-page-repairs.jsonl`. Claude never changes code, settings or control.
- The status route shows `live: { ok, lastOkAt, problem, map, repairsToday }` so phones can say why the numbers are slow.

## Breaker decision loop (dry run by default)
`breaker-runtime.js` asks `control-logic.decide()` every 10 s using the live readings and records what it WOULD do
(`breaker-decisions.jsonl`, and `breaker` in the status JSON). Unknown inputs (pump, external load, battery size `BANK_WH`, meter budget)
make it hold. It can only switch when `BREAKER_SENDER=1`, a Tuya cloud login file `tuya-login.json` (a copy of the monitor login) exists next to the other state, and
`BREAKER_ENABLED`, `BREAKER_APPROVED`, `BREAKER_COMMANDS` are `1` and `BREAKER_DRYRUN=0`. The one supervised test is started by creating the file
`breaker-armtest-now` in the state directory (it is removed first, so it cannot repeat). The grid reading comes from the inverter, never from the Tuya cloud.

## Owner requests from the phone ("Request grid ON / OFF")
`grid-requests.js` answers them on the server (needs HOST_AI=1 and the breaker sender). It claims the request, checks the same gates as the
loop (all three flags and BREAKER_DRYRUN=0, no latched fault, fresh data), switches once through `command-sender.sendManual`, reads the
result back from the inverter, and closes the request as CONFIRMED, UNCONFIRMED or REJECTED with a plain reason. ON is the safe direction.
OFF also needs: grid present, battery above reserve, runway long enough, pump known to be off. Keep ON / Keep OFF holds the automatic loop.

## Safety memory across restarts
- Before any OFF is sent (automatic, manual or the supervised test) the server writes "we may have cut the grid" to `breaker-runtime.json`. After a restart it still knows, so the restore rule can still work.
- A breaker fault is also written there. While it is remembered, the server sends nothing. After checking the breaker, the owner clears it by creating the file `breaker-clear-fault` in the state folder (`sudo touch /var/lib/solar-master/breaker-clear-fault`).
- Keep ON / Keep OFF hold the automatic loop only. The supervised test (`breaker-armtest-now`) ignores them.
- Billing never blocks a restore when the battery is at or below the reserve.
