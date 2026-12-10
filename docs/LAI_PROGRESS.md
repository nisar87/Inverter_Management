# LAI-01 … LAI-14 — progress (checkpoint 1)

Branch `chatgpt/v2-final-integration`. CI-verified head: `c15f79f` (run 48476511642: JVM 789/789, emulator 104/104, lint unchanged). Later commits are listed with their status.

| Package | LAI | Status | Code | Tests |
|---|---|---|---|---|
| 1 Experience database, equipment identity | LAI-01 | CI verified | Room v16: `experience_episode`, `knowledge_item`, `ai_consultation`, `equipment_profile` (`data/db/Experience.kt`); `ExperienceModel` (situation, normalised and absolute features, strategies, confidence, versions); night plans are now Room episodes written only by the deciding phone; `EquipmentProfiles` | `ExperienceModelTest`, `ExperienceRepositoryTest` (device) |
| 2 Retention and archival schema | LAI-07 | CI verified | `DataRetention`, `RetentionRepository`, `daily_summary`; the 180-day prune is removed; 3-year raw / permanent knowledge; summary, archive and open-episode gates; owner deletion in the Data screen | `RetentionTest`, `RetentionDeviceTest` |
| 3 Situation recognition, reuse | LAI-02 | CI verified | `CaseBasedReasoning`: applicability (same bank, absolute scale) before similarity; familiar, partial or unfamiliar; conflicts flagged; bounded demand correction (only ever more cautious); `ExperienceRecall` | `CaseBasedReasoningTest` |
| 4 Proactive AI consultation | LAI-03 | CI verified (fake providers) | server `/api/device/ai/consult`, schema `consult-1`, cautious bounded proposals only, no code, commands or links; `AiConsultant` triggers (unfamiliar, conflicting, poor outcome, new equipment, low confidence); recorded before sending; validated again on the phone | `ai-consult.test.js`, `KnowledgeTest`, `AiConsultantTest` (device) |
| 5 Outcome learning and promotion | LAI-04, LAI-12 | CI verified | `KnowledgeRepository`: AI suggestion → simulation-tested (replay) → observed → established; contradiction retires and reverts; known mistakes are not re-adopted; the planner uses usable knowledge only | as above |
| 6 Equipment replacement and recalibration | LAI-05 | CI verified | household evidence across inverter epochs (`HistoryIdentity.household`); `EquipmentRecalibration` (knowledge classes, provisional share 0.8 / 0.7, validation by verified specs plus 10 conservative nights, charging limits never scaled); readiness asks for new-bank limits | `EquipmentRecalibrationTest` |
| 7 Lifelong battery intelligence | LAI-06 | CI verified | `BatteryLifetime`: per-bank night observations (Ah to low-voltage point, sag, low-voltage minutes) kept permanently; like-for-like trend; a decline lowers the usable share; no state-of-health figures | `BatteryLifetimeTest` |
| 8 Encrypted portable archive | LAI-09 | Pushed (`2933b5c`), CI running | `ArchiveKeys` (random archive key wrapped under the owner's 26-character recovery key); archive-key sealing; consistent single-transaction export | `ArchiveKeysTest` |
| 9 Google Drive | LAI-08, LAI-10 | Next | — | — |
| 10 Shared knowledge, multi-phone | LAI-11 | Partly done: deciding-phone-only learning, server-side de-duplicated consultations, shared intelligence snapshot | — | — |
| 11 Premium UI, automatic workflows | LAI-13, LAI-14 | Next | — | — |
| 12 Independent audit | all | Next | — | — |

Acceptance scenarios covered so far: familiar situation reuse; unfamiliar → consultation; incorrect AI reply rejected and kept; AI unavailable → safe local operation; a previously successful strategy contradicted → reassessed and reverted; battery capacity change; chemistry change; inverter replacement (household continuity); three-year retention boundary; AI provider identity kept with each consultation.
Open: Drive interruption, corruption and revocation with a fake Drive; phone loss with the archive; multi-phone knowledge; long-dataset UI.
