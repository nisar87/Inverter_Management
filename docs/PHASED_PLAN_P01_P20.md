# Phased plan for P01–P20 (permanent connectivity, global configuration, autonomous recovery)

Date: 12 December 2026. Status: PLAN ONLY. Nothing below is built yet. No architecture commitment is made until Gate F (feasibility) passes.
Evidence words used in this plan: IMPLEMENTED (code exists), TESTED (automated test exists), VERIFIED (observed on real equipment or a real server), PENDING, BLOCKED.
The code review was done by reading the repository; the Kotlin app cannot be compiled in this workspace, so app code stays "IMPLEMENTED, not VERIFIED here" until CI says otherwise.

## 1. What already exists (code review, by requirement)

| Req | Existing code | Gap |
|---|---|---|
| P01 global Tuya | App reads the breaker over LAN every minute (`service/TuyaMonitor.kt`, `core/TuyaProtocol.kt`, `TuyaDecode.kt`). Server holds `TUYA_DEVICE_ID`/`TUYA_LOCAL_KEY` in its vault and hands them only to the healthy master phone (`server/server.js`, `vault.js`). | No cloud path. Nothing on the server talks to Tuya. Phone must be on the home network. |
| P02 authorization | None (LAN key only). | Whole feature: store, renew, persist, single refresher, revoke vs outage. Test scripts exist (`scripts/tuya_monitor.py`). |
| P03 reauthorization UX | None. | Needs the Gate F result on link and Album routes. |
| P04 REST/MQTT monitoring | Server `poller.js` shows the pattern for the inverter vendor: one request a minute for all viewers, 403 pause of 65 min, bounded Retry-After, installation-wide cooldown. | Same pattern for Tuya (adaptive 2 min, jittered backoff, central request accounting). MQTT cause still open (see Gate F). |
| P05 telemetry | LAN decode of breaker data points in `TuyaDecode.kt`. Cloud list seen: energy counters, frequency, leakage, relay, fault bitmap, raw `phase_a`. | Cloud decode of `phase_a` (voltage, current, power) is a guess until compared with LAN and the Smart Life app. Value state (measured, calculated, unavailable, stale) is not modelled end to end. |
| P06 energy ledger | `core/MeterLedger.kt` + `MeterAccounting`/`MeterEngine`: lifetime counter per physical meter in hundredths of kWh, integer maths, meter change with boundary reading, unassigned gaps never guessed. Sync uses natural keys so a reading is never counted twice (`SharedSyncEngine.kt`, `server/shared.js`). | Ledger lives on the phone. No server ledger across sources (LAN, REST, MQTT). Reset to zero, rollover, device replacement, implausible-jump rules, raw audit trail and "recovered vs estimated" labelling must be checked and extended. |
| P07 outage handling | `GridDetector.kt`, `AdaptiveChargeRecovery.kt` (an interruption seen by the inverter is not proof of an upstream outage), `AlertEngine`/`AlertStatePolicy`. | No cause model for "Tuya unreachable". No persisted outage log with start, duration, cause (suspected or confirmed) and recovery time. |
| P08 automatic recovery | Command interlocks, fences and generations (`CommandInterlocks.kt`, `authority.js`); durable journal with torn-tail repair (`journal.js`). | Recovery state machine for the server connector; replay guard for expired commands after a server restore; once-per-outage notification. |
| P09 restoration charging | `AdaptiveChargeRecovery.kt` (weather scenarios, consecutive-hour rules), 40 A / 10 A limits, Tuner ceiling. | Re-check against every P09 bullet once outage records exist. No blind restore of old commands: verify. |
| P10 global configuration | Server journal of versioned, ordered, idempotent events for meters, bills, maintenance, preferences; minute history; AI ledger; vault of server credentials. | Field-by-field audit of what is still phone-only (inverter, battery, automation, dashboard, notification settings, learned models). Incremental versioned config sync for those. |
| P11 zero-setup new phone | Pairing by single-use QR, pinned TLS identity, enrol by address and passcode in public mode (`pairing.js`, `tls.js`, `DeviceLinkRepository.enroll`). | New phone must not need an address or QR scan from the server screen if the owner signs in. A stable endpoint that survives a VM IP change does not exist: the pin and origin are tied to the host. |
| P12 single controller | `authority.js`: exactly one controller, generations fence stale actors, journaled before taking effect. A phone that cannot ask the server is not the controller (`DeviceLink` OFFLINE/UNLINKED never automate). | Server as permanent authority is deferred. Verify the manual-control path of an offline phone as well. |
| P13 migration | Two-step transfer, owner-acknowledged takeover, rotate, device list. | Fencing binds only phones that ask the server; an offline old phone could still act locally. Needs lease expiry so authority lapses without contact. Audit trail view for the owner. |
| P14 offline app | Cache and sync engine exist. Offline never authorizes automation. | Freshness indicators and "pending vs confirmed" labels: audit. |
| P15 safety | `TuyaSwitch.kt` is a separate file, off by default, needs a valid dispatch fence. | Keep. Add a rule in code that cloud data older than a set age can never feed a switching decision, with a test. |
| P16 security and recovery | TLS pinning, hashed device credentials, replay-safe journal, encrypted vault (AES-256-GCM, recovery key, installation-bound). | Vault copy goes to the owner's Drive through the controlling phone, so server backup depends on a phone. Need server-originated encrypted backups of journals and ledger, integrity check, and a restore drill on a clean VM. |
| P17 efficiency | `docs/SERVER_FREE_VM.md` (e2-micro, Node). Server uses no heavy dependencies. | Measure RAM and CPU with the Tuya connector. The SDK is Python: decide between a small Python sidecar and a Node port of the protocol (AES-GCM, HMAC signing; about 800 lines in the SDK). |
| P18 UX | Existing app. | Connection and freshness indicators, "Reconnect Tuya" screen. |
| P19 verification | Large CI suite exists (build, android-device, product quality workflows). | New server-side and recovery tests listed in phases below. |
| P20 process | This plan and the tracker. | — |

## 2. Gate F — feasibility, must pass before any architecture commitment

Running now on the server: `scripts/tuya_monitor.py` under `scripts/tuya_monitor_supervisor.sh` (read-only; single instance; atomic token saves; metrics log).

| # | Check | Pass rule |
|---|---|---|
| F1 | Token renewal | At least 3 automatic renewals (about 6 h) with no QR scan; new expiry recorded each time. |
| F2 | Single refresher | Only one process holds the lock; a second start is refused (VERIFIED 12 Dec). Refresh tokens rotate, so a second process would break the first. |
| F3 | Restart survival | Kill the process (VERIFIED: restarted by supervisor, same login). Then a server reboot with the owner's approval. |
| F4 | 24 h REST record | Success rate, response time, changed values, stale time, counter anomalies, gaps. Pass target: no auth failure, no counter decrease, poll gaps explained. |
| F5 | MQTT root cause | The SDK subscribes only devices with `set_up` true, and only the "/sta" or "/pen" topic. The monitor now logs the flag and counts every raw message. Pass: either push works, or REST is declared primary. |
| F6 | Decoding | `phase_a` voltage, current, power compared with LAN and Smart Life screenshots taken at the same time (one ask to the owner). |
| F7 | Long-term access | Whether Solar Master can have its own client registration without a subscription, and what Tuya's terms say about using Home Assistant's client. Read-only research; no application is filed without approval. |
| F8 | Cost | No new paid service. Existing IPv4 charge only. |

If F7 fails or is unclear, fall back to Tailscale or WireGuard to the home router so the server uses the LAN protocol (already decided as fallback; needs owner approval for any router change).

## 3. Phases (after Gate F)

Each phase ends with evidence recorded in `docs/REQUIREMENTS_TRACKER.md`. No phase turns on physical switching. All server work stays inside the e2-micro limits.

- **Phase 1 — Server Tuya connector (P01, P02, P04, P05).** Choose Python sidecar or Node port. Token in the server vault; one refresher; atomic save; renewal margin; classify errors as revoked, rate-limited, or temporary. REST poll about every 2 min with jitter and exponential backoff; central request counter; one poller for all phones. Output: typed readings with state (measured, calculated, unavailable, stale) and age. Acceptance: Gate F results reproduced by automated tests against a fake Tuya service; 24 h real run; restart and renewal logged.
- **Phase 2 — Reconnect Tuya (P03).** Notify once, fresh request, Save QR Image, Open Tuya Smart or Copy Link where the owner's phone test shows they work, auto-detect success, auto-regenerate, resume. Acceptance: test on the owner's phone; no data lost across re-login.
- **Phase 3 — Server energy ledger (P06).** Port the meter logic to the server journal: one counter stream per physical meter, source-tagged raw readings, de-duplication across LAN, REST and MQTT, reset and rollover rules, implausible-jump quarantine (kept, not dropped), replacement handling, billing periods, daily to annual totals, reconciliation against utility readings, labels "recovered total" vs "estimated spread". Acceptance: property tests for duplicates and out-of-order input; replay of the real 24 h log; no unknown shown as zero.
- **Phase 4 — Outage and recovery (P07, P08, P09, P14).** Persisted outage record (start, duration, cause with confirmed or suspected, recovery time); causes never inferred from a failed request alone; one notification per outage; recovery steps in order (auth, REST, ledger reconcile, config sync, operating-condition check); expired commands never replayed; fresh data required before charging recovery. Acceptance: simulated grid loss, internet loss, Tuya outage, server restart, double failure.
- **Phase 5 — Global configuration (P10, P11, P14).** Field-by-field audit; server holds versioned configuration and learned state; phone keeps a cache; incremental sync with conflict rules. Stable endpoint design (needs an owner cost decision, because a name that survives an IP change may need a domain or a tunnel). Acceptance: a freshly installed app reaches the same state with no typed values.
- **Phase 6 — Migration and lost phone (P12, P13).** Lease expiry for the controller role, atomic revoke, delayed-command rejection, lost-phone recovery by the owner, audit view. Acceptance: offline old phone cannot act after transfer, tested with a fake clock and real phones.
- **Phase 7 — Backup and disaster recovery (P16).** Encrypted server-originated backups of journals, ledger, config, automation state; integrity check; restore on a clean VM; restored server refuses pending or expired commands. Backup target needs an owner choice (Drive or another cheap store); no purchase without approval.
- **Phase 8 — Server as automation authority (P12, P15).** Owner direction, 12 December 2026, after the remote switch test passed: the grid cut-or-not decision is to be built on this path (server decides from the live situation, then switches the breaker through the Device Sharing SDK). Design rules recorded now, nothing built or enabled: (1) the decision stays deterministic, using the existing AutoLogic, commissioning limits and owner priorities (backup first, battery life, billing); AI never issues the command; (2) the decision needs fresh inputs, both inverter data (about 1 min) and breaker state (MQTT push plus REST), each with a maximum age; stale or missing data means no switching, an alert, and the breaker left as it is; (3) one command at a time through the single controller, with generation fencing, a command ledger entry before sending, read-back confirmation by MQTT and REST, no blind retry, and a stop-and-alert if the state is uncertain; (4) the local LAN switch of the phone stays as the fallback and the two paths never run together; (5) a failed or unconfirmed command never triggers another one automatically; (6) per-day switch-count limits and a manual override that always wins. Enabling it needs the Gate F results, the failure-mode tests (offline breaker, expired token, command refused, duplicate command), the external audits, and the owner's separate written approval. Until then: deferred and disabled. Starts only after Phases 1–7 are VERIFIED and the owner separately approves; physical switching stays off until independently validated.
- **Phase 9 — Full verification (P19).** The whole P19 list with automated tests plus real-world checks that need no switching.

## 4. Decisions that will need the owner later (not now)
1. Python sidecar or Node port for the Tuya connector (technical; I will recommend).
2. Stable endpoint: domain or tunnel, and its cost.
3. Backup target.
4. Router access for the Tailscale or WireGuard fallback, only if F7 fails.
5. A server reboot test.

## 5. Not changed
Existing safety limits (40 A max, 10 A base), manual controls, one controller, automatic control approvals as recorded, cloud switching disabled, phone-off autonomy deferred not removed, no release before the external audits pass and the owner approves.
