# LAI-01 … LAI-14 and LAI-FINAL-01 … 08 — progress

Branch `chatgpt/v2-final-integration`. CI-verified head: `821b14d` (run 48539567770: JVM 791/791, server 189/189, emulator 99/99 + Room↔Node 10/10, schema history 1..16, lint I1/W28 — the one extra warning is the dependency-version notice for play-services-auth). Requirement-level detail: `LAI_TRACEABILITY.md`.

| Package | LAI | Status | Code | Tests |
|---|---|---|---|---|
| 1 Experience database, equipment identity | LAI-01 | CI verified | Room v16: `experience_episode`, `knowledge_item`, `ai_consultation`, `equipment_profile` (`data/db/Experience.kt`); `ExperienceModel` (situation, normalised and absolute features, strategies, confidence, versions); night plans are now Room episodes written only by the deciding phone; `EquipmentProfiles` | `ExperienceModelTest`, `ExperienceRepositoryTest` (device) |
| 2 Retention and archival schema | LAI-07 | CI verified | `DataRetention`, `RetentionRepository`, `daily_summary`; the 180-day prune is removed; 3-year raw / permanent knowledge; summary, archive and open-episode gates; owner deletion in the Data screen | `RetentionTest`, `RetentionDeviceTest` |
| 3 Situation recognition, reuse | LAI-02 | CI verified | `CaseBasedReasoning`: applicability (same bank, absolute scale) before similarity; familiar, partial or unfamiliar; conflicts flagged; bounded demand correction (only ever more cautious); `ExperienceRecall` | `CaseBasedReasoningTest` |
| 4 Proactive AI consultation | LAI-03 | CI verified (fake providers) | server `/api/device/ai/consult`, schema `consult-1`, cautious bounded proposals only, no code, commands or links; `AiConsultant` triggers (unfamiliar, conflicting, poor outcome, new equipment, low confidence); recorded before sending; validated again on the phone | `ai-consult.test.js`, `KnowledgeTest`, `AiConsultantTest` (device) |
| 5 Outcome learning and promotion | LAI-04, LAI-12 | CI verified | `KnowledgeRepository`: AI suggestion → simulation-tested (replay) → observed → established; contradiction retires and reverts; known mistakes are not re-adopted; the planner uses usable knowledge only | as above |
| 6 Equipment replacement and recalibration | LAI-05 | CI verified | household evidence across inverter epochs (`HistoryIdentity.household`); `EquipmentRecalibration` (knowledge classes, provisional share 0.8 / 0.7, validation by verified specs plus 10 conservative nights, charging limits never scaled); readiness asks for new-bank limits | `EquipmentRecalibrationTest` |
| 7 Lifelong battery intelligence | LAI-06 | CI verified | `BatteryLifetime`: per-bank night observations (Ah to low-voltage point, sag, low-voltage minutes) kept permanently; like-for-like trend; a decline lowers the usable share; no state-of-health figures | `BatteryLifetimeTest` |
| 8 Encrypted portable archive | LAI-09 | CI verified (`2933b5c`) | `ArchiveKeys` (random archive key wrapped under the owner's 26-character recovery key); archive-key sealing; consistent single-transaction export | `ArchiveKeysTest` |
| 9 Google Drive | LAI-08, LAI-10 | CI verified with a fake Drive (`95da682`, test fix `821b14d`); real OAuth is GATE | `DriveArchive` (resumable upload, chained HMAC manifests, 1 MiB chunks), `ArchiveRepository` (daily delta, weekly snapshot, verified-through only after read-back, discover, recover), `GoogleDrive` (`drive.file`), `ArchiveCard` | `ArchiveDriveTest` (3: interruption, replacement phone and corruption, revocation and offline) |
| 10 Shared knowledge, multi-phone | LAI-11 | CI verified (`b38c273`) | server `knowledge.row` (controller only, newest wins); phone push by watermark, apply by natural-key upsert | `knowledge-sync.test.js`; `RoomSyncIntegrationTest#permanentKnowledgeReplicates…` |
| 11 Premium UI, automatic workflows | LAI-13, LAI-14 | CI verified build (`2e603d7`); AI-derived basis line `2b6ed96` | Activity › Care › Learning; Home plan basis; backup attention | build, lint, existing UI tests |
| 12 Audit | all | CI verified (`ee15cb4`, run 48541510259); report `LAI_FINAL_REPORT.md` | `LAI_TRACEABILITY.md`; added acceptance tests for old-backup restore and provider change (`ec7a1f5`); four further consultation reasons (`2b6ed96`) | `RecoveryRestoreTest`, `AiConsultantTest`, `ConsultationTriggerTest` |

All eighteen section-19 scenarios have a named automated test (see `LAI_TRACEABILITY.md`).

## LAI-FINAL round (review of 10 December, evening)

| Commit | What |
|---|---|
| `8309e0e` | Maven 429 retry, writable Gradle cache, release signing evidence |
| `636bce8` | Archive integrity (change capture, atomic exports, streaming, Drive-derived chain) and qualified retention; schema 17 |
| `835fe6b` | Principles beyond night demand, consult-2, daytime consultations, transfer by physics, measured-only capacity, drift, async authority |
| `4ef8e07` | Schema 17 export, Drive token/session handling per Google guidance |
| `ee3f476` | Three-year archive test; frame time split UI vs render; release-configuration profiling |
| `edb28f2` | Lifecycle tests, Drive disconnect/reconnect, AI allowance priority, owner guides — CI run 48564362864 fully green (JVM 805, server 192, emulator 118 + Room/Node 10) |
| `a3f1e60` | Change capture bounded on phones without authority |
| `ec59b33` | Per-bank ledger device test, reports — CI run 48571397150 fully green |
| `c347ddb` | Final acceptance items 1–5 — CI run 48579395941 fully green (JVM 806, server 192, emulator 122 + Room/Node 10) |
| final | Consolidated traceability, report and owner instructions (documentation only) |

Requirement detail: `LAI_TRACEABILITY.md`. Evidence: `LAI_FINAL_REPORT.md`. Owner setup: `GOOGLE_DRIVE_SETUP.md`, `AI_CONFIGURATION.md`.
