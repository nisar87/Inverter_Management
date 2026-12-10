# LAI-01 … LAI-14 — final evidence report

Branch `chatgpt/v2-final-integration`. Final verified commit `ee15cb4`, CI run 48541510259 (both jobs green). Nothing was merged to
`main` or `dev`, deployed or released. Real actuation stays disabled (`NoActuator`, simulation only). No paid AI call was made, no
Google account was authorised, and no live vendor API was used. Requirement-level status, including every PARTIAL, GATE and NOT DONE
item, is in `LAI_TRACEABILITY.md`.

## CI evidence of the final commit

| Check | Result |
|---|---|
| JVM unit tests | 794 / 794 in 113 suites |
| Node server tests | 189 / 189 |
| Emulator instrumentation | 101 / 101 |
| Real Room ↔ real Node server | 10 / 10 |
| Room schema history | versions 1 … 16 consistent; `16.json` committed |
| Lint | Information 1, Warning 28. The one added since the FINAL phase is Gradle's notice that a newer `play-services-auth` exists |
| APK | CI artifact `SolarMaster-apk` (debug build of `ee15cb4`) |

## Packages

| # | LAI | Commit(s) | Production code | Tests (all passing on the final run) |
|---|---|---|---|---|
| 1 | 01 | `f39aaa6` | `data/db/Experience.kt`, `HistoryDb.kt` (v16, `MIGRATION_15_16`), `core/ExperienceModel.kt`, `data/ExperienceRepository.kt` | `ExperienceModelTest`, `ExperienceRepositoryTest`, `UpgradeTest`, `MigrationFailureTest` |
| 2 | 07 | `76a2543` | `core/DataRetention.kt`, `data/RetentionRepository.kt`, Data screen deletion | `RetentionTest`, `RetentionDeviceTest` |
| 3 | 02 | `644a33e` | `core/CaseBasedReasoning.kt`, `data/ExperienceRecall.kt` | `CaseBasedReasoningTest` |
| 4–5 | 03, 04, 12 | `299f692`, `2b6ed96` | server `ai-advisor.js` (`consult`), `server.js` route; `core/Knowledge.kt`, `data/KnowledgeRepository.kt`, `data/AiConsultant.kt` | `ai-consult.test.js`, `KnowledgeTest`, `ConsultationTriggerTest`, `AiConsultantTest` (5) |
| 6 | 05 | `36b4a1c` | `core/EquipmentRecalibration.kt`, `EquipmentProfiles` | `EquipmentRecalibrationTest`, `ExperienceRepositoryTest` |
| 7 | 06 | `c15f79f` | `core/BatteryLifetime.kt`, `BatteryLifetimeRepository` | `BatteryLifetimeTest` |
| 8 | 09 | `0064572`, `2933b5c`, `ec7a1f5` | `core/ArchiveKeys.kt`, `core/RecoveryStream.kt` (format 3), `data/RecoveryRepository.kt` | `ArchiveKeysTest`, `RecoveryStreamTest`, `RecoveryRestoreTest` (7), `FullYearRecoveryTest` |
| 9 | 08, 10 | `95da682`, `821b14d`, `ee15cb4` | `core/DriveArchive.kt`, `data/ArchiveRepository.kt`, `data/GoogleDrive.kt`, `ui/ArchiveCard.kt` | `ArchiveDriveTest` (3) |
| 10 | 11 | `b38c273`, `ee15cb4` | server `shared.js` `knowledge.row`; `SharedSyncEngine`, `RoomSyncStore` | `knowledge-sync.test.js`, `RoomSyncIntegrationTest#permanentKnowledgeReplicates…` |
| 11 | 13, 14 | `2e603d7`, `2b6ed96` | `ui/LearningScreen.kt`, `data/IntelligenceOverview.kt`, Home plan basis, backup attention | build, lint, existing UI and frame-timing tests |
| 12 | all | `ec7a1f5`, `b23e246`, `ee15cb4` | audit corrections listed below | as listed |

## Corrections made by the audit (package 12)

- No test showed that an old backup could not bring back a command, a lease, an approval or knowledge that was later contradicted.
  The test `anOldBackupDoesNotResurrectCommandsAuthorityOrContradictedKnowledge` now exercises this on real Room.
- A change of AI provider was untested; `aChangedProviderKeepsEarlierKnowledgeAndItsProvenance` now covers it.
- Only five of the eleven consultation reasons in the specification existed. Four more were added, each based on measured evidence:
  repeated ineffective plans, declining backup, demand clearly above plan, and a change of season.
- The Drive recovery flow did not ask the owner to confirm the installation; it now stops on the review and asks.
- A consultation answered after it was first shared never reached the other phones; its time is now the answer time.
- Home did not say whether tonight's plan rests on an AI-derived idea; it now does.

## Migration and data preservation

- `MIGRATION_15_16` only adds tables. The upgrade from released v1 through v16 is device-tested (`UpgradeTest`), and the committed
  schema history 1 … 16 is checked on every CI run.
- The 180-day decision prune is removed. Raw data is kept for 3 years, and it is pruned only after these steps:
  - daily summaries exist;
  - a verified archive exists (when one is configured);
  - no open episode depends on the data.
  
  Knowledge, consultations, significant episodes, summaries, bills and maintenance are kept permanently (`RetentionDeviceTest`).
- A restore never replaces newer local data. Experience tables use a newest-copy-wins rule by natural key; all other tables are
  insert-only.

## Security and privacy

- Archives use chunked AES-GCM with a fresh nonce for each chunk. The random archive key is wrapped under the owner's 26-character
  recovery key, which the app shows once and never stores.
- Drive manifests are HMAC-authenticated and chained. A part counts only after it has been read back and its hash matched; any
  corruption refuses the whole restore.
- The following are never exported or uploaded:
  - credentials, tokens, keys or leases;
  - approvals or pairing data;
  - pending commands;
  - the server URL or membership;
  - bill authority and meter-account identity.
  
  Coverage: `RecoveryRepository.NEVER`, the excluded tables, and the old-backup test.
- Drive uses only the `drive.file` scope. Cloud file names are opaque. The OAuth token is never written by the app.
- AI replies are bounded to a planned-demand factor (1.0 – 1.5) and extra reserve (0 – 15 %), and are checked against the schema on
  both the server and the phone. Code, commands and links are refused.

## Performance (emulator, software rendering, no GPU)

- Full-year recovery (525 600 rows, 4.24 MB file):
  - export 17.6 s, review 11.0 s, restore 18.4 s;
  - a repeat restore adds nothing (26.6 s);
  - peak heap 35 MB of 192 MB.
- In-process frame timing (p50 / p90): energy-meters 52 / 84 ms, data 51 / 84 ms, maintenance 67 / 100 ms, settings 50 / 84 ms.
  - The adb gfxinfo run on the final commit gives p50 150 ms and p90 200 ms on the demo Home.
  - These are emulator figures without a GPU. They are not phone performance, and the target phone has not been profiled.
- Cold start on the final commit: 1.7 – 2.0 s (earlier runs 1.3 – 1.5 s, same emulator class; runs vary).
- The profile's crash buffer on the final run held a native crash inside the emulator's system WebView. This app uses no WebView,
  and no crash or ANR of `pk.nisar.solarmaster` was logged. The profile script now prints which process crashed and a count of the
  app's own crashes, so the next run is unambiguous.

## Remaining limitations

- The solar array and breaker have no equipment identity of their own.
- Solar harvest, charging exposure and forecast error are kept permanently but not linked into each episode.
- No consultation reason exists yet for an unexplained change in equipment performance or for an improvement opportunity, because
  neither has a defined measured signal.
- There is no formal drift statistic. Season change and battery-epoch binding are the safeguards.
- Only night plans are experience episodes. Minute decisions stay in the permanent decision log.

## External blockers (need the owner; nothing done)

- Google: an OAuth client and consent screen in the owner's Google Cloud project, the owner's own sign-in, and a re-read of the
  current upload and quota guidance before Drive is switched on.
- AI: a paid provider key and the owner's spending approval. AI stays off by default.
- Physical commissioning: verified battery and inverter limits, and qualified commissioning before any real actuation.
- Merge, release and deployment: owner approval.
