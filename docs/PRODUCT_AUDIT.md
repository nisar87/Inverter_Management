# Product audit: who really drives each feature (13 Dec 2026)

Plain words. This checks, for every feature the owner asked for, **who makes it run in production today**: the server alone, a phone, or the owner. Nothing here changes code.

## The one big finding

The owner chose: **the Google server is the one collector, the phone only reads.** The server now collects the inverter readings (good), but **everything else that used to run when a phone collected was never moved to the server**. When a phone is linked, `Engine.pollStatus` takes the `membership -> pollServer` branch and **skips** `pollOnce`. Only `pollOnce` runs these:

- `AlertEngine.evaluate` (all warnings)
- `History.saveLive` (phone history)
- `captureMinute` and `SharedSync.pushTelemetry` (the data the server's AI, forecast and long history need)
- `Automation.run`
- battery and charge-recovery learning (`noteRecoveryLive`, `ChargeRecoveryRepository.observe` get `null`)

So after linking: no alerts, no minute history, no controller telemetry, no AI evidence. The server has no code of its own for any of these (see table).

Proof on the real VM listing (`/var/lib/solar-master`): `minute-history.jsonl` last written 12 Dec 22:01 UTC and never again; only `load-log.jsonl` keeps growing. `intensive-campaign.jsonl` holds only the approval line (12 Dec 16:36 UTC), no calls.

## Test without any phone

Real server + fake vendor, VM-like settings (meter B, playbook, AI campaign on, fake key), no phone, 6+ minutes (`/tmp/audit-run/run.js`). Result:

- Grew: `load-log.jsonl` only. `/api/status`, `/api/summary`, `/api/series`, `/api/loads` all answer.
- Never appeared: `meter-b.json`, `playbook.json`, `ai-ledger.jsonl`, forecast, alerts, backup files. `minute-history.jsonl` stayed at 75 bytes (no rows added).
- `/api/ai/status` says `enabled:false`, campaign `not_authorized` (a fresh install; the real VM is authorized but still makes no call).
- Every `/api/device/...` route (meter, playbook, backup, solar, intelligence) refuses with 401 without a paired phone. These features have no way to run without a phone.

## Table

| Feature | Who drives it | Works without a phone? | Evidence | Verdict | Fix |
|---|---|---|---|---|---|
| Live readings, every 60 s | Server (`Poller`, `setInterval(tickVendor)`) | Yes | `server.js:549`; test run; VM `load-log.jsonl` fresh | WORKS | - |
| Graphs 30 min / 1 h / 6 h / 24 h | Server (`/api/device/series` from load-log) | Yes | `server.js:281` (max 1440 min) | WORKS | - |
| History longer than 24 h, "full history" | Only a phone uploads minute history (`/api/device/history/batch`) | No | `minute-history.jsonl` stopped 12 Dec 22:01; series capped at 1440 min | BROKEN | M |
| Warnings and alerts | Phone `AlertEngine`, only inside `pollOnce` | No, and not when linked either | `Engine.kt:113`; server has no alert or push code | BROKEN | M (phone) / L (server push) |
| Push when the phone is closed | Nothing | No | no FCM, email or webhook in `server/*.js` | NOT WIRED | L |
| Bill and 170 kWh meters A/B | Phone Room ledger; server tracker only takes hand-typed readings | No | `meter-b.json` never created; `insights-wiring.js` only `addReading` | NEEDS OWNER | M |
| Weather forecast, learned solar | Phone fetches weather (controller only), posts to `/product/solar` | No | no weather call anywhere in `server/`; needs owner coordinates | NOT WIRED (server) | M |
| Battery charge, reserve, learning | Phone, from `localObservation` | No; gets `null` when linked | `Engine.kt` `noteRecoveryLive(...)` | BROKEN when linked | M |
| Backup reserve > battery life > billing decision | Phone `SimController` (simulation); `control-logic.js` not used by `server.js` | No | no `control-logic` require in `server.js` | NOT WIRED (server) | L |
| Breaker control by the server | Nothing. No actuator code on server; app is `NoActuator` | n/a | no `command-sender` or `breaker-readback` use in `server.js` | NOT WIRED (flags off, by design, until commissioning) | L, owner gate |
| Tuya breaker, read-only | Phone on home Wi-Fi only (`TuyaMonitor`, `if (master)`) | No | LAN protocol; VM cannot reach the home network | NEEDS OWNER (decide: phone only, or a home bridge) | L |
| Phone never sends electrical commands | App (`NoActuator`) | n/a | traceability; e2e gate proves no vendor writes | WORKS | - |
| Google Drive backup | Server timer, but off | Only if enabled | `BACKUP_ENABLED` unset on VM; needs owner Google consent | NEEDS OWNER | S for me, owner step |
| AI advice and learning (US$100 campaign) | Only the controller phone asks (`/api/device/ai/consult`); server never starts a call | No | `intensive-runtime.js` `consult` needs `qualifyObservation` from phone telemetry **and** matching minute history; both dead | BROKEN | M (feed telemetry) or L (server starts calls) |
| AI reports, questions (normal mode) | Phone asks; also blocked while a campaign is active | No | `normalAiAllowed` / `campaign_reports_not_yet_available` | BROKEN (same cause) | with the AI fix |
| Pairing and phones | Server (`authority.jsonl`) | Yes | `authority.jsonl` on VM | WORKS | - |
| Secure link (own certificate, fingerprint) | Server | Yes | test run, VM | WORKS | - |
| Maintenance reminders | Phone | No | app only | WORKS on phone, not server | S |

## Top 5 problems, biggest first

1. **A linked phone stops its whole data pipeline** (alerts, history, telemetry, battery learning). The server has nothing to replace it. Smallest fix: after `pollServer` succeeds, run the same steps (`AlertEngine`, `History.saveLive`, `captureMinute`, `pushTelemetry`) on the server reading. Proper fix: do them on the server.
2. **The AI never starts.** It needs the controller phone's telemetry plus matching minute history. Problem 1 is why neither exists. Even after problem 1 is fixed, a call only happens while the app is open.
3. **No warning reaches the owner when the phone is closed.** The server has no alert logic and no push channel.
4. **History stops at 24 hours** and long-term learning data stopped on 12 Dec 22:01.
5. **Forecast and Tuya data live only on the phone** (weather needs the controller phone and owner coordinates; the cloud server cannot reach the home Tuya breaker). The "server does everything" idea does not hold for these. The owner must choose: phone stays the source for these, or add a small home bridge.

Also noted: the real breaker and server-side decisions do not exist in the server code at all. That is safe today (flags off), but "server decides and switches" is not built.

## Limits of this audit

Code reading plus a fake-vendor run on this machine. I did not look at the owner's real phone. The 9-minute run was read at 6 minutes; later minutes were not checked.


## Fix status (branch claude/linked-pipeline)

What was broken: a phone linked to the server took the "read from server" branch and never ran the follow-up work (warnings, own history, learning).

Fixed in `Engine.afterServerReading` (runs after every good server reading, on every linked phone):
- All warnings and their Android notifications, from the server's reading (same `AlertEngine` rules, nothing changed).
- New warning "Your server is not reachable": raised after the phone gets no answer for 10 minutes, cleared when it answers again.
- The phone's own history row (`History.saveLive`). Battery full-charge learning needs this row, so it works again.
- Battery recovery learning now gets the real reading (controller phone only, as before).
- The Monitoring service now also starts on a linked phone that holds no inverter key (it did not start before).

Decided NOT to do:
- The phone does not push minute rows or controller telemetry any more. The server writes its own minute history and runs its own AI (PR #19, `server/host-ai.js`); a second upload would double-count.
- `Automation.run` is not run on a linked phone: it asks the inverter service for settings, and the phone makes no inverter-service request. It was a dry run only. The decision simulation (`SimController`) already runs on every poll.

Tests added: `LinkedPhonePipelineTest` (device test), two new fake-vendor warning modes, and a gate step that makes the fake inverter overload or fault and fails if the linked phone does not post the warning.

Still not fixed (needs your decision or more work): warnings still reach you only through the phone (no push when the phone is off), Tuya breaker reading, weather, server-side decisions.
