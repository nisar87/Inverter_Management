# Audit package: control path (for the external reviewer)

Scope: the only code that can turn a decision into a physical action (cut or restore the grid breaker, set charge amps).
Status: NOT enabled. All gates are OFF. No release has been made. No audit has been done yet.

## What to review (in order of risk)
1. `server/command-sender.js` - the only path to a Tuya command. Gates `enabled`, `breakerSwitchingApproved`, `commandsEnabled` must all be exactly true and `dryRun` false. Re-checks freshness, fence, manual override, and that the decision is still current. Needs an independent read-back. Restores after a failed cut. Rate limit on cuts. `armTest()` is one off-then-on cycle.
2. `server/breaker-readback.js` - read-back from the inverter's own AC input (vendor feed). Stale or missing = no reading.
3. `server/control-logic.js` - decides cut / restore / charge amps. Holds and alerts on any sensor disagreement.
4. `server/tuya-connector.js`, `server/tuya-transport.js` - the transport, the ledger, the in-flight and unknown-outcome rules.
5. `server/authority.js`, `server/auth.js` - one authoritative controller, sessions.
6. `server/ai-advisor.js`, `server/intensive-*.js`, `server/playbook.js` - AI is advice only; breaker, amp, volt, limit and reserve keys are auto-rejected for AI.

## Claims to test
- Nothing is sent while any gate is closed or dryRun is on.
- Any doubt (stale, disagreement, timeout, error, clock step back, unknown outcome) means do nothing and alert.
- A command with a request but no result is never repeated (`outcome-unknown`).
- The AI cannot issue electrical commands or change safety limits.
- Manual controls and existing Tuya schedules and protections are never disabled by the server.

## Known limits (be honest)
- The breaker read-back uses the vendor feed (about 1 reading a minute). A power cut looks like an open breaker, so a mismatch raises a fault; it never sends another command.
- Charge amps command code is not configured; the sender refuses it until it is.
- The Tuya transport has only been tested against fakes. No real read-only test from the server has been done yet.
- Manufacturer limits for the Phoenix TX-2500 batteries are not confirmed from a datasheet.
- The phone app UI for the server has been compiled and unit tested only; it has not been seen on a device.

## How to run the checks
`cd server && node --test test/*.test.js` (400 tests at the time of writing), `python3 scripts/secret_scan.py tree`.
CI: GitHub Actions "Build APK" on branch `claude/auto-control`.
