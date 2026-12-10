# LAI-01 … LAI-14 and LAI-FINAL-01 … 08 — final evidence report

Branch `chatgpt/v2-final-integration`. The final commit and its CI run are named in `LAI_PROGRESS.md`. Nothing has been merged to
`main` or `dev`, deployed or released. Real actuation stays disabled (`NoActuator`, simulation only). No paid AI call was made, the
owner's Google account was not authorised, and no live vendor API was used. Status of every requirement, including what remains
PARTIAL or GATE: `LAI_TRACEABILITY.md`.

## CI evidence (run 48564362864, commit `edb28f2`; later commits are listed in LAI_PROGRESS.md)

| Check | Result |
|---|---|
| JVM unit tests | 805 / 805 in 115 suites |
| Node server tests | 192 / 192 |
| Emulator instrumentation | 118 / 118 |
| Real Room ↔ real Node server | 10 / 10 |
| Room schema history | versions 1 … 17 consistent; `17.json` committed |
| Lint | Information 1, Warning 28 (unchanged; the extra one since FINAL is a newer `play-services-auth` notice) |
| Maven HTTP 429 | resolved: `scripts/gradle_retry.sh` retries only refused or interrupted downloads, and the Gradle cache is writable on this branch; every run since `8309e0e` resolved dependencies |
| App crashes during the emulator run | 0 (`PROFILE_APP_CRASHES 0`) |

## The installable artifact

- CI artifact **`SolarMaster-apk`** (file `SolarMaster-1.0.<run>.apk`) is the **release** build, not a debug build. The earlier
  report called it a debug build; that was wrong.
- It is signed with the owner's release key from GitHub secrets and is not debuggable. Every build checks and prints this:
  - signing: APK Signature Scheme v2, one signer, certificate `CN=Solar Master, O=Nisar Ahmad, C=PK`;
  - SHA-1 `faac6aaf8314114d1133ed519cc28d988ae317f3`;
  - SHA-256 `109b8931480ae4f957462ffb9ad4fb77f2b947415c4d1d2d2b3f3d0540471261`;
  - the build fails on a debug certificate or a debuggable release.
- Run 48564362864 produced versionCode 302, targetSdk 35, APK SHA-256 `d248e7a7225fbd5851042f069122059f85e1a1add63e69351394e803a49638c7`.
- A `benchmark` build type exists only for profiling: it is the release configuration signed with the debug key and is never
  distributed.

## What was corrected in this round

### LAI-FINAL-01 Comprehensive AI-assisted learning
- **Six bounded principle kinds** (`core/Principles.kt`):
  - night demand and reserve;
  - how much expected solar to count on;
  - extra reserve while recovering;
  - share of the bank's energy to plan with;
  - meter allowance to keep in hand;
  - when cost decides between safe options.
- **How the planner applies them.** It reads them through `PlanAdjustments` and clamps them again. Cautious kinds can only raise the
  reserve or lower what is counted on; ranking kinds only order options that already passed every safety test.
- **Each kind has its own deterministic test** (`PrincipleValidation`):
  - replay of saved nights through the real planner;
  - or issued forecasts against measured harvest.

  An AI reply is never evidence.
- **Consultation schema `consult-2`** on server and phone: up to three proposals, refused if out of bounds or command-like.
- **Consultations through the day** (`DaytimeIntelligence`):
  - recovery (morning);
  - measured solar shortfall, i.e. equipment performance (midday);
  - improvement opportunity from replay (evening);
  - drift (daily);
  - missing knowledge after an equipment change.
- **Server trigger fix.** The server now accepts every reason the phone uses. Earlier it would have refused three of them.

### LAI-FINAL-02 Transferable intelligence
- **Transfer by physics** (`PrincipleTransfer`, `KnowledgeRepository.transfer`):
  - household numbers carry over; a reserve is re-expressed as the same energy on the new bank;
  - chemistry-family numbers carry over within the family only, and are re-tested first;
  - bank-specific and array-specific numbers never carry over;
  - what is missing is asked about.
- **Equipment epochs** for the solar array and the breaker.
- **No crossing of boundaries.** The recall cache is bound to the installation, battery bank and array. Background jobs re-check
  authority and identity before every commit.

### LAI-FINAL-03 Battery intelligence and outcome quality
- **Capacity of a replacement bank** moves only with physical measurement, never because predictions were successful:
  - the measurement is amp-hours delivered from a full-charge reference to the bank's low-voltage point;
  - the value used is the lower fifth of those measurements, never above 0.9;
  - a lower measurement lowers it at once.
- **Per-bank ledger:**
  - charge and discharge throughput;
  - days that reached full charge;
  - minutes of high- and low-voltage exposure;
  - measured nights, and how many started from full;
  - maintenance records.
- **Episodes keep three judgements apart** — prediction accuracy, measured battery behaviour, and action effectiveness (always "not
  applicable, simulated") — together with:
  - the day's harvest;
  - the issued forecast and its error;
  - outages in the previous 24 hours;
  - the relevant settings;
  - the next day's harvest, once known.
- **Drift detection.** When recent nights are clearly worse than earlier ones, the knowledge is taken out of use and re-tested.

### LAI-FINAL-04 Google Drive archive integrity
- **Change capture** (triggers and the `archive_change` table, schema 17). Incremental archives carry exactly what was inserted or
  corrected since the last verified one, whatever the rows' own timestamps say:
  - late imports;
  - contradicted knowledge;
  - answered consultations;
  - re-made summaries.
- **Exports are never mistaken for finished.** Each export is written to a temporary file, hashed while streamed, recorded, and
  only then renamed into place.
- **Bounded memory.** Uploads read 1 MiB slices from disk; downloads stream to files while being hashed; manifests are bounded.
- **Chain state comes from Drive.**
  - A manifest that reached Drive before the phone recorded it is committed, not repeated.
  - A manifest number is never written twice.
  - A damaged or ambiguous newest record starts a fresh full chain.
  - A restore never presents an older state as complete.
- **Authority is re-checked** before the manifest is written and before anything is recorded.
- **Pairing a replacement phone after recovery moves the archive with it** — never into another installation.
- **Behaviour of an upload session matches Google's published guidance:**
  - any 4xx inside a session starts a new session;
  - retries use jittered backoff capped at 64 s;
  - a rejected token is cleared and asked for once more.
- **Phones without authority.** Their change-capture bookkeeping is cleared rather than left to grow; their next archive, if any,
  is then a full snapshot.

### LAI-FINAL-05 Permanent data quality and retention
- **Qualified summaries:**
  - verified sources of this installation only;
  - one reading per minute;
  - conflicts counted and left out;
  - unconfirmed sources kept apart;
  - battery figures tied to the bank in use that day.
- **One transaction per day.** Each day is re-summarised and pruned in the same transaction.
- **Unarchived rows stay.** Rows changed since the last verified archive are kept, whatever their age.
- **Late arrivals.** Readings that arrive after a day was pruned are counted on its summary, never merged into it.

### LAI-FINAL-06 Authority and asynchronous work
- `AsyncAuthority` re-checks authority and identity at every commit point:
  - learning results;
  - AI requests (a request after authority was lost is not sent and spends nothing);
  - knowledge sharing (checked per row);
  - archive state;
  - retention (checked per day).
- Restore and replication never take a contradicted, answered, observed or retired state back to an earlier one.

### LAI-FINAL-07 Performance
See the next section.

### LAI-FINAL-08 Integration readiness
- `GOOGLE_DRIVE_SETUP.md`: exact OAuth configuration, with the release certificate's SHA-1, and recovery-key handling.
- `AI_CONFIGURATION.md`: cost sizing and steps.
- The server keeps the last quarter of the owner's monthly cap for safety-relevant and equipment questions. The cap is never
  exceeded.
- The Data screen can disconnect and reconnect Google Drive.

## Measurements (emulator: x86_64, API 34, no GPU — software rendering)

| Measurement | Debug build | Release configuration |
|---|---|---|
| Cold start (3 runs) | 1.84 – 1.95 s | 1.03 – 1.05 s |
| Scripted scrolling, app's UI-thread work per frame (p50 / p90) | 11.0 / 43.1 ms | **3.8 / 20.2 ms** |
| Same frames, render thread (p50 / p90) | 85.6 / 109.2 ms | 85.2 / 102.1 ms |
| Same frames, total (p50 / p90) | 200 / 252 ms | 200 / 261 ms |
| Memory (PSS) | 59 MB | 59 MB |

In-process frame metrics for the production screens:
- UI thread: 0.2 – 0.6 ms (p50).
- Render thread: 19 – 35 ms (p50).
- Totals: 54 – 100 ms.

**Conclusion.** On this emulator the slow frames come from rendering, not from the app's own work:
- the render thread and buffer handling dominate in both builds;
- in the release configuration the app's own work per frame is about 4 ms at the median;
- the debug build's extra UI-thread time is debug-build overhead.

One app-side change was made: cards no longer clip every frame unless they are clickable. Its effect is not separable on this
emulator. The target phone (Galaxy S26 Ultra) has not been profiled, so no claim is made about its frame rate.

Archive and recovery at scale (through the production repositories, fake Drive):

| Dataset | Result |
|---|---|
| 3 years + late import (1 620 000 minute rows), snapshot 12.7 MB, delta 0.35 MB | the upload was resumed after a dropped connection and a killed process, and only the rest of the file was sent; recovery onto an empty database took 139 s; a repeat recovery added 0 rows; peak heap 38 MB of 192 MB |
| 1 year (525 600 rows), passphrase package 4.2 MB | export 23.5 s, review 15.3 s, restore 32.0 s, repeat 46.4 s, peak heap 19 MB |

## Remaining limitations

- The benefit of the grid-budget and economic principles cannot be scored per night while switching is simulated. They are verified
  only not to change safety outcomes.
- Full-charge reference and exposure thresholds of the per-bank ledger are fixed by chemistry family (lead-acid or lithium); the maker's
  own voltages are not used for them yet.
- Recovery of three years takes about 2.5 minutes on the emulator, because the archive is read twice: once to review it, once to
  apply it.

## External blockers (owner; nothing done)

- **Google:** create the Cloud project, the Android OAuth client for package `pk.nisar.solarmaster` with SHA-1
  `FA:AC:6A:AF:83:14:11:4D:11:33:ED:51:9C:C2:8D:98:8A:E3:17:F3`, and the consent screen. Publish it to In production to avoid
  Testing's seven-day limit. Then authorise on the phone.
- **AI:** a provider key, current prices and a monthly cap on the owner's server (`AI_CONFIGURATION.md`).
- **Physical commissioning:** verified battery and inverter limits, and qualified commissioning, before any real actuation.
- **Merge, release and deployment:** owner approval.
