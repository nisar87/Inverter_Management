# LAI-01 … LAI-14 — requirement traceability

Every sub-requirement of the LAI specification (sections 4–17 and the acceptance scenarios of section 19) is listed here with its
status, the production code and the test evidence. Status words:

- **CI VERIFIED**: production code exists and an automated test exercises it through the real path (Room, the Node server, the
  Android lifecycle or the UI) on CI.
- **IMPLEMENTED**: production code exists and is used; the test is at function level only.
- **PARTIAL**: part of the requirement is done; the remainder is named.
- **GATE**: cannot be finished without an owner action, an external approval or physical commissioning.
- **NOT DONE**: not implemented; reason given.

A table or a screen on its own never counts as complete.

## LAI-01 Permanent experience database

| Requirement | Status | Evidence |
|---|---|---|
| Room-based, not JSON files | CI VERIFIED | Room v16 `experience_episode`, `knowledge_item`, `ai_consultation`, `equipment_profile`, `daily_summary` (`data/db/Experience.kt`); `MIGRATION_15_16`; `UpgradeTest` from released v1 |
| Situation evidence: installation, equipment epochs, versions, time and season, solar actual and forecast, demand, reserve and uncertainty, meter identity and remaining allowance, constraints, alternatives | IMPLEMENTED | `ExperienceModel.situation/features/strategies`; meter remaining per meter, active meter, essential load, pump state, intent, policy |
| Situation evidence: recent AC absence, current inverter settings | PARTIAL | grid state over the night is part of the outcome (`GridDuringNight`); the settings snapshot is not copied into the episode |
| Decision evidence: strategies considered, predictions, confidence, AI consulted, AI rationale, rejected alternatives and reasons, final decision, policy version | CI VERIFIED | `ExperienceEpisode.strategies/chosen/confidence/consultationKey/knowledgeUsed/engineVersion/policyVersion`; `ExperienceRepositoryTest` |
| Outcome evidence: actual demand, grid during the night, dawn reserve, objective met, keep/revise/retire | CI VERIFIED | `PlanOutcomes.evaluate`; `PlanOutcomeTest`, `ExperienceRepositoryTest` |
| Outcome evidence: solar harvested, charging exposure, forecast error per episode | PARTIAL | kept elsewhere permanently (daily summaries, forecast accuracy, battery nights) but not linked into the episode |
| Simulated / predicted / executed / observed / verified distinguished; a hypothetical is never a success | CI VERIFIED | `DecisionStatus`; `strategyExecuted` only for EXECUTED; `objectiveMet` null for simulated plans; `aNightPlanIsOneEpisodeAndASimulatedOutcomeNeverClaimsSuccess` |
| Explainable after raw telemetry expires | CI VERIFIED | episodes and summaries are permanent; `RetentionDeviceTest` |

Only night plans are recorded as experience episodes. Every minute decision is in the permanent decision log, not as an episode.

## LAI-02 Situation recognition and reuse

| Requirement | Status | Evidence |
|---|---|---|
| Principles, not settings (bounded demand factor and extra reserve, never a current or switching rule) | CI VERIFIED | `PlanningHypothesis`; `ConsultCodec` refuses anything else |
| Steps 1–9 (context, retrieve, applicability, compare, reuse, consult, validate, observe, improve) | CI VERIFIED | `PlanningContext` → `ExperienceRecall.refresh` → `CaseBasedReasoning.assess` → `IntelligenceEngine.plan` → `AiConsultant` → `KnowledgeRepository.simulateAndPromote` → `PlanOutcomeRepository` → `KnowledgeRepository.observe`; `AiConsultantTest`, `CaseBasedReasoningTest` |
| Normalised features with absolute limits kept | CI VERIFIED | `nightOverUsable`, `harvestOverNight`, `headroomOverNight` plus `abs`; different scale → not applicable (`CaseBasedReasoningTest`) |
| Similar is not identical | CI VERIFIED | familiar, partial or unfamiliar; conflicting cases flagged; correction only in the cautious direction |

## LAI-03 Proactive AI

| Requirement | Status | Evidence |
|---|---|---|
| Automatic consultation: unfamiliar, conflicting, unusual battery behaviour, poor recovery, abnormal demand, repeatedly ineffective, season change, new equipment, low confidence | CI VERIFIED (fake provider) | `AiConsultant.signals/trigger`; `ConsultationTriggerTest`, `AiConsultantTest` |
| Unexplained equipment performance change; material improvement opportunity | NOT DONE | no measured signal defined yet that would not be a guess |
| Compact structured evidence with alternatives | CI VERIFIED | `AiConsultant.evidence`; server `sanitizeConsultation` |
| Strict versioned response schema; no code, commands, links or configuration | CI VERIFIED | server `parseConsultation` (`consult-1`, CODEISH filter), phone `ConsultCodec`; `ai-consult.test.js`, `KnowledgeTest` |
| Never operates equipment or changes safety limits | CI VERIFIED | proposals change only planned demand and extra reserve; interlocks are separate (`DecisionPipelineTest`) |
| Consultation, evidence, provider, model and validation kept permanently | CI VERIFIED | `ai_consultation`; `aChangedProviderKeepsEarlierKnowledgeAndItsProvenance` |
| Rejected and contradicted proposals kept; known mistakes not re-adopted | CI VERIFIED | `KnowledgeRepository.knownMistake`; `aKnownMistakeIsNotAdoptedAgain…` |
| Spending: no artificial cap on usefulness; one per trigger per day; identical evidence answered once for all phones; cost recorded | CI VERIFIED | request key per trigger and day; server de-duplication; `costMicroUsd` |
| Actual paid use | GATE | requires the owner's separate approval and key; AI is off by default |
| AI unavailable → safe local plan, recorded | CI VERIFIED | `whenAiIsUnavailableNothingChangesAndThatIsRecorded` |

## LAI-04 Predictive optimisation

| Requirement | Status | Evidence |
|---|---|---|
| Compare feasible strategies with forecasts, demand distribution, reserve uncertainty, meter allowance, tariff, pump and essential loads, intent | CI VERIFIED | `IntelligenceEngine.plan`; `IntelligenceEngineTest`, `PlanReplayTest` |
| Strategy steers decisions; interlocks independent; intent first | CI VERIFIED | `Snapshot.plannedStrategy`, `DecisionPipeline`; `DecisionPipelineTest` |
| Reassess on material change | IMPLEMENTED | plan rebuilt every controller tick from the current context |
| Temporarily raising charging current | GATE | needs verified limits and commissioning; actuation is off |
| No claim of global optimality | IMPLEMENTED | the app names the chosen strategy among those evaluated and never calls it optimal |

## LAI-05 Equipment replacement and recalibration

| Requirement | Status | Evidence |
|---|---|---|
| Three knowledge classes kept apart | CI VERIFIED | `EquipmentRecalibration` classes; household evidence across inverter epochs (`HistoryIdentity.household`); per-epoch profiles |
| Retire without deleting; new identity; specs captured; provisional parameters | CI VERIFIED | `EquipmentProfiles.ensure`; `aChangedBatteryRetiresTheOldProfileAndKeepsIt` |
| Immediate recalculation for a larger bank; household knowledge not relearned | CI VERIFIED | usable share from new specs × provisional factor; `EquipmentRecalibrationTest` |
| Never scale charging currents; chemistry change requires new validation | CI VERIFIED | `EquipmentRecalibrationTest`; readiness asks for new-bank limits |
| Consult AI on new equipment | CI VERIFIED | `NEW_EQUIPMENT` trigger |
| Solar array and breaker as separate equipment epochs | PARTIAL | inverter and battery epochs only; the array and breaker have no identity of their own yet |

## LAI-06 Lifelong battery

| Requirement | Status | Evidence |
|---|---|---|
| Permanent per-bank night record (Ah to low-voltage point, sag, low-voltage minutes) | CI VERIFIED | `BatteryLifetimeRepository.record`; `BatteryLifetimeTest` |
| Like-for-like comparison; decline lowers planning share | CI VERIFIED | `BatteryLifetime.trend`, `planningFactor` |
| No invented health, life, electrolyte or temperature | IMPLEMENTED | no such figure exists in code or UI |
| New bank gets a new model; old record kept | CI VERIFIED | per-epoch records |
| Throughput, full-charge references, maintenance per bank | PARTIAL | kept in the existing cycle analysis and maintenance log, not joined per epoch |

## LAI-07 Retention

| Requirement | Status | Evidence |
|---|---|---|
| Raw 3 years; summaries, knowledge, consultations, significant episodes, bills, maintenance, safety events permanent | CI VERIFIED | `DataRetention`; `theThreeYearBoundaryPrunesRawDataButNeverPermanentKnowledge` |
| Summaries first; archive verified; open episodes respected | CI VERIFIED | `RetentionRepository` gates; `retention waits for a verified archive` (`ArchiveDriveTest`) |
| 180-day decision prune removed | CI VERIFIED | migration and retention code |
| Owner export and deletion | IMPLEMENTED | Data screen: encrypted export, owner deletion of raw data |

## LAI-08 Google Drive

| Requirement | Status | Evidence |
|---|---|---|
| `drive.file` only; official API; no password | IMPLEMENTED | `GoogleAuth`, `GoogleDriveRest`; scope verified against Google's auth guide |
| Account authorisation, renewal, revocation behaviour | PARTIAL / GATE | revocation and offline handled (`revokedAccessOrNoConnectionPausesBackupsButNothingElse`); the real OAuth client and consent screen need the owner's Google Cloud setup |
| Opaque names; folder layout | IMPLEMENTED | `SolarMaster/<opaque>/…` with no household data in names |
| Incremental archives, periodic snapshots, compressed, immutable parts, authenticated chained manifests | CI VERIFIED | `ArchiveFormat`, `ArchiveManifest`; `ArchiveDriveTest` |
| Resumable upload, durable progress, idempotent retry, no duplicates | CI VERIFIED | `ResumableUpload`; `anInterruptedUploadResumesWithoutDuplicates…` |
| Completeness verified before it counts | CI VERIFIED | verified-through moves only after read-back |
| Consistent transactional export, never a live file copy | CI VERIFIED | single read transaction; `FullYearRecoveryTest` |
| Bounded background work; no per-minute upload | IMPLEMENTED | daily delta, weekly snapshot |
| Re-verify quotas and upload guidance | GATE | auth guide checked; upload and quota pages to be re-read before activation |

## LAI-09 Encryption and recovery

| Requirement | Status | Evidence |
|---|---|---|
| AES-GCM, unique nonces, chunked | CI VERIFIED | `RecoveryStream` format 3; `RecoveryStreamTest` |
| Recovery key usable without the old phone | CI VERIFIED | `ArchiveKeys`; `aReplacementPhoneRecoversWithTheRecoveryKey…` |
| Never uploads keys, tokens, credentials, leases, pending commands | CI VERIFIED | `RecoveryRepository.NEVER`, excluded tables; `anOldBackupDoesNotResurrectCommandsAuthorityOrContradictedKnowledge` |
| Staged validation, duplicate prevention, conflicts, recoverable transactions | CI VERIFIED | review → apply with journal; `RecoveryRestoreTest` |
| Old data never restores authority or commands | CI VERIFIED | same test |
| Independent local export | CI VERIFIED | passphrase export in the Data screen |

## LAI-10 Phone replacement

| Requirement | Status | Evidence |
|---|---|---|
| Discover, confirm, recover, validate, restore knowledge and history, resume learning | CI VERIFIED (fake Drive) | `ArchiveRepository.discover/recover`; portable knowledge re-keyed (`RecoveryRestoreTest`) |
| Installation confirmation in the recover flow | IMPLEMENTED | the recover flow stops on the review and asks the owner to confirm, with a warning for another installation (`ArchiveCard`) |
| Authority and credentials re-established separately | CI VERIFIED | nothing authority-bound restored |
| Status: last verified backup, recoverable through, pending, problem | IMPLEMENTED | `ArchiveCard`, Learning view, Home attention |
| Real Google account on a new phone | GATE | owner authorisation |

## LAI-11 Multi-phone

| Requirement | Status | Evidence |
|---|---|---|
| Same knowledge on every phone | CI VERIFIED | `knowledge.row` replication; `permanentKnowledgeReplicatesFromTheControllerOnlyAndTheNewestCopyWins` (real Room + real Node server) |
| Only the controller learns or decides | CI VERIFIED | server refuses viewers; `PlanOutcomeRepository.binding` |
| No duplicate consultations or learning records | CI VERIFIED | server de-duplication; natural-key upsert |
| No foreign installation data; no authority from backup | CI VERIFIED | installation scope; restore exclusions |
| Drive not a lock; coordination independent of the archive | IMPLEMENTED | archive code has no role in authority |
| Answered consultation updates replicated | CI VERIFIED (pending run) | a consultation's time is its answer time when answered; `permanentKnowledgeReplicates…` extended |

## LAI-12 Learning quality

| Requirement | Status | Evidence |
|---|---|---|
| Levels: AI suggestion, hypothesis, simulation-tested, observed, established, contradicted, retired | CI VERIFIED | `KnowledgeStatus`; `AiConsultantTest` |
| Learning never changes safety policy | CI VERIFIED | bounded parameters only |
| Chronological replay without future data | CI VERIFIED | `PlanReplayTest` |
| Correlation not causation; simulated plans prove nothing | CI VERIFIED | `PlanOutcomeTest` |
| Revert to an earlier validated revision | CI VERIFIED | `…ContradictionFallsBackToThePreviousRevision` |
| No experimentation or deliberate discharge | IMPLEMENTED | no such path exists; actuation off |
| Drift across seasons and equipment | PARTIAL | season change triggers consultation; knowledge is bound to a battery epoch; no formal drift statistic |

## LAI-13 Automatic operation

| Requirement | Status | Evidence |
|---|---|---|
| No manual consultations, backups, synchronisation or recalibration | CI VERIFIED | automatic triggers, daily archive, replication, recalibration on profile change |
| Owner involvement only when necessary; one attention centre | IMPLEMENTED | readiness card plus backup problems on Home |

## LAI-14 Premium interface

| Requirement | Status | Evidence |
|---|---|---|
| Home: what, why, local knowledge vs AI-derived, incomplete evidence, attention | IMPLEMENTED | decision brief with plan basis line; readiness and backup attention |
| Deeper views: household pattern, consultations, decisions and outcomes, battery lifetime, equipment, forecast accuracy, knowledge, backup | IMPLEMENTED | Activity › Care › Learning (`LearningScreen`, `IntelligenceOverview`) |
| Progressive disclosure | IMPLEMENTED | each section is one line until opened |
| No invented scores | IMPLEMENTED | counts and measurements only |
| Auto / Keep ON / Keep OFF preserved | CI VERIFIED | unchanged controls; existing UI tests |

## Section 19 acceptance scenarios

| Scenario | Status | Test |
|---|---|---|
| Familiar situation | CI VERIFIED | `CaseBasedReasoningTest` |
| Unfamiliar situation | CI VERIFIED | `anUnfamiliarSituationConsultsOnce…` |
| Incorrect AI recommendation | CI VERIFIED | `anIncorrectReplyIsRejectedAndItsEvidenceKept` |
| AI unavailable | CI VERIFIED | `whenAiIsUnavailableNothingChanges…` |
| Successful strategy becomes unsuitable | CI VERIFIED | `aKnownMistakeIsNotAdoptedAgainAndContradiction…` |
| Battery capacity change | CI VERIFIED | `EquipmentRecalibrationTest`, `aChangedBatteryRetires…` |
| Battery chemistry change | CI VERIFIED | `EquipmentRecalibrationTest` |
| Inverter replacement | CI VERIFIED | household history across inverter epochs (`HistoryIdentity`, `RecoveryRestoreTest#anotherInverterKeepsReadingsButNotTrust`) |
| Three-year retention | CI VERIFIED | `theThreeYearBoundaryPrunes…` |
| Phone lost or replaced | CI VERIFIED (fake Drive) | `aReplacementPhoneRecoversWithTheRecoveryKey…` |
| Interrupted Drive upload | CI VERIFIED (fake Drive) | `anInterruptedUploadResumesWithoutDuplicates…` |
| Corrupted archive | CI VERIFIED (fake Drive) | same test, corruption step |
| Authorisation revoked | CI VERIFIED (fake Drive) | `revokedAccessOrNoConnection…` |
| Multiple phones | CI VERIFIED | `permanentKnowledgeReplicates…`, server de-duplication tests |
| Offline operation | CI VERIFIED | `revokedAccessOrNoConnection…` (offline step) |
| Old backup restored | CI VERIFIED | `anOldBackupDoesNotResurrectCommandsAuthorityOrContradictedKnowledge` |
| Long-term dataset | CI VERIFIED | `FullYearRecoveryTest` (525 600 rows, peak heap 35 MB), `FrameTimingTest` |
| AI provider changed | CI VERIFIED | `aChangedProviderKeepsEarlierKnowledgeAndItsProvenance` |
