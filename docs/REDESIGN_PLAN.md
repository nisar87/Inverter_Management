# Interface redesign: plan and status

Goal (owner): a clean, elegant app where the front screen shows only what matters, everything is grouped, and things are easy to find.

## Principles (from Material 3 and from how good energy apps are built)
- The front screen answers three questions in seconds: is the system making power, how is the battery, what is the house using. It shows the live flow, the grid state, and the meters. Nothing else.
- Everything else sits one tap away (progressive disclosure), grouped by purpose, with plain names.
- One place for each thing. Settings is a short list of groups; each group opens its own page.
- Warnings are few and clear. When something needs the owner, say what and what to do, in short plain words.
- No new control path. The app still records and explains; it does not switch the breaker or change the inverter.

## Phase 1 (done, in the release after v1.0.379)
- Front page: live flow, grid and decision controls, meters. Decision detail, forecast, maintenance and today's totals are under "More details".
- Settings: eight groups (App and updates, Inverter, Battery, Meters/rates/site, Whole-house breaker, Monitoring, Data/backup/help, Security).
- Backup: progress message, no silent hang, "Make a new recovery key", warning until the key is confirmed.
- Logs: backup setup steps and screen names are logged (no readings, no secrets) so a problem can be traced from the diagnostics.

## Phase 2 (next)
- Energy area: one clear order (Meters, Usage, Outlook) with short names and a short line under each tab saying what it is for.
- Activity area: split "what the app decided" from "things that need care" (alerts, maintenance, phones), with a count badge on the tab when something needs attention.
- One consistent card style, spacing and type scale across all screens; check contrast and large-text layouts.
- Short plain-language help line on each screen.

## Not changed on purpose
- Safety text, simulation-only wording, and all existing tests of those claims.
