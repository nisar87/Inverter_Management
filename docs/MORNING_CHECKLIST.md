# Morning checklist (12 Dec 2026)

Built and tested overnight (all OFF by default, nothing switches equipment):
- Server: settings sync route, controller lease (off unless AUTHORITY_LEASE_MS is set), outage record,
  Tuya connector + transport (not yet run against the real service), control logic (decides only, disabled),
  usage learning from the 4-year history, encrypted backup bundle (no Google Drive upload yet).
- Phone: server status/settings client and offline fallback (written, not yet wired into screens).
- Weather: radiation inputs, calibration seed (needs a build to verify).

Decisions made by the owner: the Google server is the one controller (no home phone controller);
the passcode stays as the owner set it; grid on/off rules are the ones already agreed.

Still waiting for the owner (not done without a clear yes):
1. Open the server to the phone (firewall/port).
2. Turn on grid cutting (needs failure tests + audits + written yes).
3. Turn on AI live switching (the owner turns it on himself).
4. Release (after audits).
5. Google sign-in for backup upload to Drive.
6. Add AI_CAP_MICRO_USD to the server settings before any AI use.
