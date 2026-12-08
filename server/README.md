# Solar Master web server (M7)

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
* Monthly cap defaults to US$0.50 (500000 micro-dollars, Asia/Karachi calendar month). A worst-case reservation is journaled to `ai-ledger.jsonl` before each call; a timeout or crash keeps the charge. The ledger is the application's cap, not the provider's balance or invoice.
* One paid attempt per report period (`daily:2026-12-08`). Repeats and requests from other phones are served from the cache or refused, never re-sent.
* Only allowlisted numeric/boolean evidence is forwarded. Output must match a strict schema (no links, bounded length) or it is discarded.
* `GET /api/ai/status`, `POST /api/ai/report {kind, period, evidence}`, `POST /api/ai/cap {capMicroUsd}` all need a signed-in session.
* The provider adapter has only been exercised with a fake `fetch`. The first real call needs your approval and supervision.

## Shared controller authority (multi-phone)

`authority.js` keeps one controller per installation and records the owner's intent (Auto / Keep ON / Keep OFF) for every phone. State is journaled to `authority.jsonl` (`AUTHORITY_FILE`). This host records and fences; it never switches equipment.

* The first enrolled phone is the controller; others are viewers that can only submit intent requests.
* Control moves only by `transfer/begin` (current controller) then `transfer/accept` (new phone, with the nonce), or by an explicit `takeover` with `acknowledged: true` after the controller has been silent for 2 minutes. Nothing is automatic.
* Each change raises a generation. A controller or an automatic action prepared before the latest generation or the latest user intent is refused by `authorize`.
* Keep ON / Keep OFF never expire; only an explicit `AUTO` intent resumes automation. After a restart the controller's health is unknown until it sends a heartbeat.
* Open limits: devices are identified by the id they send inside the owner's single signed-in session (no per-device credential yet), there is no TLS here (use a reverse proxy), and fencing only binds actors that consult this host.
