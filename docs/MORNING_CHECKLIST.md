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


## Update (12 Dec, later morning)
Done since the first list:
- Google Drive sign-in done by the owner; real upload and read-back test passed (test file, made-up data).
- Firewall rule for port 8443 created (owner said yes). The server service is still stopped.
- Failure-mode tests merged (2 real bugs found and fixed in the Tuya connector).
- Meter tracker (meter B, 57 used at reading 13776, limit 170), backup runner, local playbook and knowledge rules merged.
- Server wiring added, all OFF unless set in server.env: BACKUP_*, GOOGLE_*, METER_*, PLAYBOOK_FILE.
- `scripts/unlock_backup.sh`: the owner types the vault key once on the server; it is kept in memory only.

Still needed (only the owner can do):
1. Run `scripts/unlock_backup.sh` on the server after each server restart (hidden typing).
2. Install the app from the final build.
3. Final release yes, after the external audit.
Not done yet: breaker command sender (being written, stays blocked), live read-only Tuya test on the server, first real daily backup with the real key, AI spending ceiling line in server.env, wiring the phone screens.
