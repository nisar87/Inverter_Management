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
| Situation evidence: recent AC absence, current inverter settings | IMPLEMENTED (no dedicated test) | `PlanOutcomeRepository.evidence`: outages and open minutes in the 24 h before the night, the relevant settings (reserve, bank, chemistry, charging limits) and the principles' effect on the plan (`situation.adjust`) are kept with each episode |
| Decision evidence: strategies considered, predictions, confidence, AI consulted, AI rationale, rejected alternatives and reasons, final decision, policy version | CI VERIFIED | `ExperienceEpisode.strategies/chosen/confidence/consultationKey/knowledgeUsed/engineVersion/policyVersion`; `ExperienceRepositoryTest` |
| Outcome evidence: actual demand, grid during the night, dawn reserve, objective met, keep/revise/retire | CI VERIFIED | `PlanOutcomes.evaluate`; `PlanOutcomeTest`, `ExperienceRepositoryTest` |
| Outcome evidence: solar harvested, charging exposure, forecast error per episode | IMPLEMENTED (no dedicated test) | day's harvest, issued low forecast and its error, the bank's measured night (`battery`), next day's harvest added once known (`enrichNextDay`); prediction, battery and action judged separately (`ExperienceModel.outcome`) |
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
| Unexplained equipment performance change; material improvement opportunity | CI VERIFIED | `DaytimeSignals.solarShortfall` (measured harvest below the issued low forecast on most recent days), `DaytimeSignals.opportunity` (replay: ≥ 30 % needlessly cautious nights, none unsafe); `DaytimeIntelligence`; `PrincipleTest#daytimeTriggersNeedEnoughFinishedDays` |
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
| Solar array and breaker as separate equipment epochs | IMPLEMENTED | `EquipmentIdentity.ARRAY` reconciled with the equipment book's panel asset; array and breaker profiles in `EquipmentProfiles.ensure`; server accepts `array` epochs |

## LAI-06 Lifelong battery

| Requirement | Status | Evidence |
|---|---|---|
| Permanent per-bank night record (Ah to low-voltage point, sag, low-voltage minutes) | CI VERIFIED | `BatteryLifetimeRepository.record`; `BatteryLifetimeTest` |
| Like-for-like comparison; decline lowers planning share | CI VERIFIED | `BatteryLifetime.trend`, `planningFactor` |
| No invented health, life, electrolyte or temperature | IMPLEMENTED | no such figure exists in code or UI |
| New bank gets a new model; old record kept | CI VERIFIED | per-epoch records |
| Throughput, full-charge references, maintenance per bank | CI VERIFIED (`KnowledgeLifecycleTest#aBanksLedgerCountsOnlyItsOwnWindowOnce`) | `BatteryLifetimeRepository.ledger` per bank epoch: throughput (one reading per minute; pruned days from verified summaries of that bank), full-charge days, high- and low-voltage minutes, measured nights and nights from full, maintenance records; kept in the profile and shown in Learning |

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
| Account authorisation, renewal, revocation behaviour | IMPLEMENTED / GATE | token renewal by `AuthorizationClient` with cache clearing on rejection; disconnect and reconnect in the Data screen; revocation and offline device-tested (`revokedAccessOrNoConnection…`); the owner's OAuth client and consent screen remain GATE |
| Opaque names; folder layout | IMPLEMENTED | `SolarMaster/<opaque>/…` with no household data in names |
| Incremental archives, periodic snapshots, compressed, immutable parts, authenticated chained manifests | CI VERIFIED | `ArchiveFormat`, `ArchiveManifest`; `ArchiveDriveTest` |
| Resumable upload, durable progress, idempotent retry, no duplicates | CI VERIFIED | `ResumableUpload`; `anInterruptedUploadResumesWithoutDuplicates…` |
| Completeness verified before it counts | CI VERIFIED | verified-through moves only after read-back |
| Consistent transactional export, never a live file copy | CI VERIFIED | single read transaction; `FullYearRecoveryTest` |
| Bounded background work; no per-minute upload | IMPLEMENTED | daily delta, weekly snapshot |
| Re-verify quotas and upload guidance | IMPLEMENTED | re-read 10 Dec (auth, uploads, quotas, Android authorisation); implementation aligned: any 4xx in a session restarts it, backoff with jitter capped at 64 s, rejected token cleared and retried once; see `GOOGLE_DRIVE_SETUP.md` |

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
| Archive bound to its installation; recovery proves nothing about local data | CI VERIFIED | see Final acceptance items 1–2 below |

## LAI-11 Multi-phone

| Requirement | Status | Evidence |
|---|---|---|
| Same knowledge on every phone | CI VERIFIED | `knowledge.row` replication; `permanentKnowledgeReplicatesFromTheControllerOnlyAndTheNewestCopyWins` (real Room + real Node server) |
| Only the controller learns or decides | CI VERIFIED | server refuses viewers; `PlanOutcomeRepository.binding` |
| No duplicate consultations or learning records | CI VERIFIED | server de-duplication; natural-key upsert |
| No foreign installation data; no authority from backup | CI VERIFIED | installation scope; restore exclusions |
| Drive not a lock; coordination independent of the archive | IMPLEMENTED | archive code has no role in authority |
| Answered consultation updates replicated | CI VERIFIED | a consultation's time is its answer time when answered; `permanentKnowledgeReplicates…` extended |

## LAI-12 Learning quality

| Requirement | Status | Evidence |
|---|---|---|
| Levels: AI suggestion, hypothesis, simulation-tested, observed, established, contradicted, retired | CI VERIFIED | `KnowledgeStatus`; `AiConsultantTest` |
| Learning never changes safety policy | CI VERIFIED | bounded parameters only |
| Chronological replay without future data | CI VERIFIED | `PlanReplayTest` |
| Correlation not causation; simulated plans prove nothing | CI VERIFIED | `PlanOutcomeTest` |
| Revert to an earlier validated revision | CI VERIFIED | `…ContradictionFallsBackToThePreviousRevision` |
| No experimentation or deliberate discharge | IMPLEMENTED | no such path exists; actuation off |
| Drift across seasons and equipment | CI VERIFIED | `KnowledgeDrift` (recent record clearly worse than earlier) → `KnowledgeRepository.reassessDrift` takes it out of use and re-tests it; `KnowledgeLifecycleTest#knowledgeWhoseRecentNightsContradictIt…`, `PrincipleTest#driftNeedsAClearlyWorseRecentRecord` |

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

## LAI-FINAL-01 … 08 (review of 10 December, evening)

| Item | Status | Production code | Tests |
|---|---|---|---|
| F1 Principles beyond night demand (charging recovery, solar contribution, reserve, grid utilisation, equipment performance, economic) | CI VERIFIED | `core/Principles.kt` (`PrincipleKind`, `Principle`, `PlanAdjustments`, `PrincipleValidation`), `IntelligenceEngine` (clamped again), `KnowledgeRepository` (per kind) | `PrincipleTest`, `KnowledgeLifecycleTest` |
| F1 Local optimiser evaluates each hypothesis itself; AI never controls equipment or widens limits | CI VERIFIED | each kind's deterministic test; cautious kinds only raise reserve, ranking kinds only order safe options | `PrincipleTest#cautiousPrinciples…`, `#eachKindHasItsOwnDeterministicTest` |
| F1 Consultations throughout the day; equipment-performance and improvement triggers | CI VERIFIED | `DaytimeIntelligence`, `DaytimeSignals`, consult-2 on server and phone | `ai-consult.test.js` (consult-2, triggers), `PrincipleTest` |
| F2 Transferable intelligence by physics; principles vs numbers vs observations | CI VERIFIED | `PrincipleTransfer`, `KnowledgeRepository.transfer`, `EquipmentProfiles.Change` | `PrincipleTest#knowledgeTransfersByPhysics…`, `KnowledgeLifecycleTest#aLargerBankKeeps…` |
| F2 Solar-array and breaker epochs | IMPLEMENTED | `EquipmentIdentity.ARRAY`, profiles | build; server `equipment.epoch` accepts `array` |
| F2 Caches and async jobs cannot cross installation, equipment or controller | CI VERIFIED | `ExperienceRecall.Scope`, `AsyncAuthority` | `KnowledgeLifecycleTest#theRecallCacheNeverCrosses…`, `#aConsultationBegunUnderAPreviousController…` |
| F3 Per-bank maintenance, throughput, full-charge references, exposure, performance | CI VERIFIED | `BatteryLifetimeRepository.ledger/refreshLedgers`, `BankLedger` | `KnowledgeLifecycleTest#aBanksLedgerCountsOnlyItsOwnWindowOnce`; shown in Learning |
| F3 Episode linkage (harvest, forecast error, outages, settings); prediction vs battery vs action | IMPLEMENTED (no dedicated test) | `PlanOutcomeRepository.evidence/enrichNextDay`, `ExperienceModel.outcome` | build; existing episode tests |
| F3 No capacity increase from successful predictions | CI VERIFIED | `EquipmentRecalibration.usableFraction` (measured from a full-charge reference only, lower fifth, never above 0.9) | `EquipmentRecalibrationTest#theShareMovesOnlyWithPhysicalMeasurement…` |
| F3 Drift detection and reassessment | CI VERIFIED | `KnowledgeDrift`, `KnowledgeRepository.reassessDrift` | `KnowledgeLifecycleTest`, `PrincipleTest` |
| F4 Bounded streaming (no whole-file reads) | CI VERIFIED | `FileSource`, `HashingOutputStream`, `BoundedBuffer`, streamed download | `MultiYearArchiveTest` (1 620 000 rows, peak heap 39 MB of 192) |
| F4 Interrupted export never treated as finished | CI VERIFIED | temp file → hash → record → rename | `ArchiveDriveTest#anInterruptedLocalExport…` |
| F4 Late imports and corrections captured regardless of timestamps | CI VERIFIED | `ChangeCapture` (triggers, `archive_change`, schema 17) | `ArchiveDriveTest#lateImports…`, `MultiYearArchiveTest` |
| F4 Consultation answers and knowledge revisions archived when updated | CI VERIFIED | change capture on UPDATE; newest-wins restore | `ArchiveDriveTest#lateImports…` |
| F4 Manifests and progress consistent across interruptions, retries, controller transfers | CI VERIFIED | chain state read from Drive; late-recorded manifest committed; no manifest number written twice | `#aManifestThatReachedDrive…`, `#aStalePhoneContinuesTheChain…`, `#authorityLost…` |
| F4 Duplicate names, expired sessions, missing parts, corrupt files, interrupted manifest commits | CI VERIFIED | `ResumableUpload`, `ArchiveFormat.restorePlan`, `recover` | `ArchiveDriveTest` (11), `ArchiveFormatTest` |
| F4 Completeness verified before the retention watermark moves | CI VERIFIED | `commit` after read-back; retention gate on unarchived rows | `ArchiveDriveTest`, `RetentionDeviceTest#aLateImport…` |
| F4 Replacement-phone recovery keeps archive and installation after fresh pairing | CI VERIFIED | `ArchiveRepository.adoptScope` (never from another installation) | `#afterRecoveryAndFreshPairing…` |
| F4 No simultaneous modification by multiple phones | CI VERIFIED | every archive file new and immutable; writer only with authority | `#aStalePhone…` |
| F5 Qualified, deduplicated, installation- and equipment-bound summaries | CI VERIFIED | `DataRetention.qualify/quality`, `RetentionRepository.summarise` | `RetentionDeviceTest#unverifiedAndConflicting…` |
| F5 Nothing removed before summarised and archived, late imports included | CI VERIFIED | per-day transaction, `rawPruned`, gate on `archive_change` | `RetentionDeviceTest#aLateImport…`, `#readingsArrivingAfterADayWasPruned…` |
| F5 Owner deletion, open episodes, source changes, interruption, three-year boundary | CI VERIFIED | per-day atomic re-summary at prune time | `RetentionDeviceTest` (4) |
| F6 Authority and identity re-checked at learning commits, knowledge sharing, AI requests, archive state | CI VERIFIED | `AsyncAuthority`, `AiConsultant.consult(valid)`, `SharedSyncEngine` per row, `ArchiveRepository.mayWrite`, retention per day | `KnowledgeLifecycleTest`, `ArchiveDriveTest#authorityLost…` |
| F6 No resurrection through stale sync or recovery | CI VERIFIED | `RecoveryRepository.TERMINAL` states never regress | `RecoveryRestoreTest#anOldBackup…`, `RoomSyncIntegrationTest` |
| F7 Frame time split, release-configuration profiling | CI VERIFIED (measurement) | `FrameTimingTest` UI vs render thread; `benchmark` build type; `scripts/framestats.py` | emulator job `PROFILE_FRAMESTATS` |
| F8 Google setup guide, AI configuration workflow | DONE | `GOOGLE_DRIVE_SETUP.md`, `AI_CONFIGURATION.md`; allowance priority on the server | `ai-consult.test.js#the last quarter…` |
| F8 Maven 429 | CI VERIFIED | `scripts/gradle_retry.sh`, writable Gradle cache | green runs since `8309e0e` |
| F8 APK configuration and signing | CI VERIFIED | release build, v2-signed with the owner's key (CN=Solar Master), not debuggable; checked on every build | `APK_SIGNING`, `APK_BADGING` lines |

## Final acceptance (review of 10 December, 20:17)

| Item | Status | Production code | Tests |
|---|---|---|---|
| 1 Archive permanently bound to an authenticated installation; adoption only when the manifests name the newly paired installation | CI VERIFIED | `ArchiveManifest.installation` (inside the MAC), `ArchiveRepository.adoptScope`, `recover`, `runOnce` (`foreign-archive`) | `ArchiveDriveTest#afterRecoveryAndFreshPairing…` (unrelated installation first, then its own), `#anArchiveMadeBeforePairingIsNotCarried…` |
| 2 Recovery onto a non-empty phone marks nothing as archived without proof | CI VERIFIED | `recover`: "verified through" empty, change-capture entries kept, `CAPTURE_GAP` → next archive a full snapshot; retention holds until it is verified | `ArchiveDriveTest#recoveryOntoANonEmptyPhone…` |
| 3 Archive rounds capture installation, controller generation and equipment; re-checked before authoritative commits; never write into a newly selected installation | CI VERIFIED | `ArchiveRepository.Context`, `allowed()`, scope-bound Store keys | `ArchiveDriveTest#aRoundStartedForOneInstallation…`, `#authorityLostDuringARound…` |
| 4 Maker-specific battery voltages for health analysis, full-charge references and exposure; provisional otherwise, no unsupported capacity conclusion | CI VERIFIED | `BatteryThresholds` (maker bulk, float, equalisation, end-of-discharge, owner-confirmed); `BatteryLifetime.observe(knee)`, ledger, `usableFraction(thresholdsVerified)`; Settings field for end-of-discharge | `EquipmentRecalibrationTest#withoutTheMakersConfirmedVoltages…`, `KnowledgeLifecycleTest#aBanksLedger…` |
| 5 A dispatched AI request may be charged after authority changes; cost reconciled, recommendation not applied | CI VERIFIED | `AiConsultant.consult` records reply and cost as not used; server settles every call against the cap; `AI_CONFIGURATION.md` | `KnowledgeLifecycleTest#aConsultationBegunUnderAPreviousController…` |
| 6 Stale traceability corrected; evidence consolidated; full CI | DONE | this file, `LAI_FINAL_REPORT.md` | final run quoted there |

## Maintenance package M01–M08 and its audit (11 December)

The full table — every M01–M08 requirement and every audit finding, with production code and regression tests — is in
`MAINTENANCE_REPORT.md`; the credential audit is in `SECURITY_AUDIT.md`; the owner's setup in `MAINTENANCE_SETUP.md`.
