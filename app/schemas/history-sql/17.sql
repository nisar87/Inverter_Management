-- history.db schema version 17, rebuilt from the migration steps by scripts/schema_history.py. Do not edit.
-- index index_ai_consultation_requestKey
CREATE UNIQUE INDEX `index_ai_consultation_requestKey` ON `ai_consultation` (`requestKey`);
-- index index_archive_change_tbl_seq
CREATE INDEX `index_archive_change_tbl_seq` ON `archive_change` (`tbl`, `seq`);
-- index index_bill_meter_identity_consumerHash
CREATE UNIQUE INDEX index_bill_meter_identity_consumerHash ON bill_meter_identity(consumerHash);
-- index index_bill_meter_identity_referenceHash
CREATE UNIQUE INDEX index_bill_meter_identity_referenceHash ON bill_meter_identity(referenceHash);
-- index index_bill_meter_identity_serialHash
CREATE UNIQUE INDEX index_bill_meter_identity_serialHash ON bill_meter_identity(serialHash);
-- index index_confirmed_bill_meter_readingDate_revision
CREATE UNIQUE INDEX index_confirmed_bill_meter_readingDate_revision ON confirmed_bill(meter,readingDate,revision);
-- index index_equipment_asset_activeKind
CREATE UNIQUE INDEX index_equipment_asset_activeKind ON equipment_asset(activeKind);
-- index index_equipment_profile_kind_retiredAt
CREATE INDEX `index_equipment_profile_kind_retiredAt` ON `equipment_profile` (`kind`, `retiredAt`);
-- index index_equipment_record_assetId
CREATE INDEX index_equipment_record_assetId ON equipment_record(assetId);
-- index index_equipment_record_relatedIssueId
CREATE UNIQUE INDEX index_equipment_record_relatedIssueId ON equipment_record(relatedIssueId);
-- index index_experience_episode_episodeKey
CREATE UNIQUE INDEX `index_experience_episode_episodeKey` ON `experience_episode` (`episodeKey`);
-- index index_experience_episode_kind_startedAt
CREATE INDEX `index_experience_episode_kind_startedAt` ON `experience_episode` (`kind`, `startedAt`);
-- index index_knowledge_item_knowledgeKey_revision
CREATE UNIQUE INDEX `index_knowledge_item_knowledgeKey_revision` ON `knowledge_item` (`knowledgeKey`, `revision`);
-- index index_knowledge_item_scope_status
CREATE INDEX `index_knowledge_item_scope_status` ON `knowledge_item` (`scope`, `status`);
-- index index_load_sample_source_localHour_atMs
CREATE INDEX index_load_sample_source_localHour_atMs ON load_sample(source,localHour,atMs);
-- index index_maintenance_event_task_id
CREATE INDEX `index_maintenance_event_task_id` ON `maintenance_event` (`task`, `id`);
-- index index_meter_journal_kind_atMs
CREATE INDEX `index_meter_journal_kind_atMs` ON `meter_journal` (`kind`, `atMs`);
-- index index_meter_journal_kind_meter_id
CREATE INDEX `index_meter_journal_kind_meter_id` ON `meter_journal` (`kind`, `meter`, `id`);
-- table ai_consultation
CREATE TABLE `ai_consultation` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `requestKey` TEXT NOT NULL, `installation` TEXT NOT NULL, `trigger` TEXT NOT NULL, `schemaVersion` INTEGER NOT NULL, `evidence` TEXT NOT NULL, `provider` TEXT, `model` TEXT, `response` TEXT, `validation` TEXT NOT NULL, `validationReason` TEXT NOT NULL, `costMicroUsd` INTEGER, `createdAt` INTEGER NOT NULL, `answeredAt` INTEGER);
-- table archive_change
CREATE TABLE `archive_change` (`seq` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `tbl` TEXT NOT NULL, `rid` INTEGER NOT NULL);
-- table bill_authority
CREATE TABLE `bill_authority` (`billId` INTEGER NOT NULL, `authority` TEXT NOT NULL, `accountEpoch` TEXT, PRIMARY KEY(`billId`));
-- table bill_meter_identity
CREATE TABLE bill_meter_identity (slot INTEGER NOT NULL, consumerHash TEXT NOT NULL, referenceHash TEXT NOT NULL, serialHash TEXT NOT NULL, consumerSuffix TEXT NOT NULL, serialSuffix TEXT NOT NULL, registeredAt INTEGER NOT NULL, PRIMARY KEY(slot));
-- table breaker
CREATE TABLE "breaker" (`sourceKey` TEXT NOT NULL, `epochSec` INTEGER NOT NULL, `importRaw` INTEGER, `closed` INTEGER, `watts` REAL, `volts` REAL, `amps` REAL, `powerFactor` REAL, `faultBits` INTEGER, `prepaidDeci` INTEGER, `quality` TEXT NOT NULL, PRIMARY KEY(`sourceKey`, `epochSec`));
-- table confirmed_bill
CREATE TABLE confirmed_bill (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, meter INTEGER NOT NULL, revision INTEGER NOT NULL, previousId INTEGER, savedAt INTEGER NOT NULL, provenance TEXT NOT NULL, readingDate TEXT NOT NULL, units INTEGER NOT NULL, amount INTEGER NOT NULL, previous INTEGER, current INTEGER, classification TEXT NOT NULL, fpa INTEGER, taxes INTEGER, fees INTEGER, subsidy INTEGER);
-- table daily_summary
CREATE TABLE `daily_summary` (`date` TEXT NOT NULL, `minutes` INTEGER NOT NULL, `pvKwh` REAL, `loadKwh` REAL, `chargeAh` REAL, `dischargeAh` REAL, `battMinV` REAL, `battMaxV` REAL, `socMin` REAL, `socMax` REAL, `sources` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `quality` TEXT NOT NULL DEFAULT 'LEGACY', `installation` TEXT, `batteryEpoch` TEXT, `inverterEpochs` TEXT, `unverifiedMinutes` INTEGER NOT NULL DEFAULT 0, `conflictMinutes` INTEGER NOT NULL DEFAULT 0, `lateRows` INTEGER NOT NULL DEFAULT 0, `unverified` TEXT, `version` INTEGER NOT NULL DEFAULT 1, `updatedAt` INTEGER NOT NULL DEFAULT 0, `rawPruned` INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(`date`));
-- table day_usage
CREATE TABLE `day_usage` (`date` TEXT NOT NULL, `pv` REAL NOT NULL, `pvBatt` REAL NOT NULL, `gridBatt` REAL NOT NULL, `battLoad` REAL NOT NULL, `gridLoad` REAL NOT NULL, `outLoad` REAL NOT NULL, `peakPv` REAL NOT NULL, `peakLoad` REAL NOT NULL, PRIMARY KEY(`date`));
-- table decision
CREATE TABLE `decision` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `time` INTEGER NOT NULL, `intent` TEXT NOT NULL, `action` TEXT NOT NULL, `reasons` TEXT NOT NULL, `actuate` INTEGER NOT NULL, `commissioning` TEXT NOT NULL, `inputs` TEXT NOT NULL);
-- table demand_event
CREATE TABLE demand_event (source TEXT NOT NULL, fromMs INTEGER NOT NULL, throughMs INTEGER NOT NULL, peakW REAL NOT NULL, referenceW REAL NOT NULL, referenceDays INTEGER NOT NULL, acknowledged INTEGER NOT NULL, PRIMARY KEY(source,fromMs));
-- table equipment_asset
CREATE TABLE equipment_asset (assetId TEXT NOT NULL, kind TEXT NOT NULL, activeKind TEXT, label TEXT NOT NULL, purchasedOn TEXT, installedOn TEXT, warrantyUntil TEXT, purchaseCost INTEGER, createdAt INTEGER NOT NULL, revision INTEGER NOT NULL, retiredOn TEXT, replacedById TEXT, PRIMARY KEY(assetId));
-- table equipment_profile
CREATE TABLE `equipment_profile` (`epochId` TEXT NOT NULL, `kind` TEXT NOT NULL, `installation` TEXT NOT NULL, `startedAt` INTEGER NOT NULL, `retiredAt` INTEGER, `predecessor` TEXT, `specs` TEXT NOT NULL, `specSource` TEXT NOT NULL, `learned` TEXT NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`epochId`));
-- table equipment_record
CREATE TABLE equipment_record (id TEXT NOT NULL, assetId TEXT NOT NULL, type TEXT NOT NULL, date TEXT NOT NULL, note TEXT NOT NULL, cost INTEGER, relatedIssueId TEXT, recordedAt INTEGER NOT NULL, PRIMARY KEY(id), FOREIGN KEY(assetId) REFERENCES equipment_asset(assetId) ON UPDATE NO ACTION ON DELETE RESTRICT);
-- table experience_episode
CREATE TABLE `experience_episode` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `episodeKey` TEXT NOT NULL, `installation` TEXT NOT NULL, `kind` TEXT NOT NULL, `startedAt` INTEGER NOT NULL, `endedAt` INTEGER, `equipment` TEXT NOT NULL, `engineVersion` TEXT NOT NULL, `policyVersion` TEXT NOT NULL, `situation` TEXT NOT NULL, `features` TEXT NOT NULL, `strategies` TEXT NOT NULL, `chosen` TEXT, `confidence` TEXT NOT NULL, `consultationKey` TEXT, `knowledgeUsed` TEXT NOT NULL, `decisionStatus` TEXT NOT NULL, `authority` TEXT NOT NULL, `outcome` TEXT, `outcomeStatus` TEXT NOT NULL, `objectiveMet` INTEGER, `permanent` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL);
-- table history_source
CREATE TABLE `history_source` (`sourceKey` TEXT NOT NULL, `kind` TEXT NOT NULL, `origin` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `credentialRef` TEXT, `equipmentEpoch` INTEGER NOT NULL, `continuity` TEXT NOT NULL, `note` TEXT NOT NULL, PRIMARY KEY(`sourceKey`));
-- table inverter_operation
CREATE TABLE inverter_operation (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, generation TEXT NOT NULL, time INTEGER NOT NULL, source TEXT NOT NULL, setting TEXT NOT NULL, oldValue TEXT NOT NULL, requested TEXT NOT NULL, dataAge INTEGER NOT NULL, state TEXT NOT NULL, note TEXT NOT NULL, opId TEXT, scope TEXT, authorityGen INTEGER, equipmentId TEXT);
-- table knowledge_item
CREATE TABLE `knowledge_item` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `knowledgeKey` TEXT NOT NULL, `revision` INTEGER NOT NULL, `scope` TEXT NOT NULL, `installation` TEXT, `equipmentEpoch` TEXT, `topic` TEXT NOT NULL, `statement` TEXT NOT NULL, `parameters` TEXT NOT NULL, `applicability` TEXT NOT NULL, `status` TEXT NOT NULL, `origin` TEXT NOT NULL, `provenance` TEXT NOT NULL, `support` INTEGER NOT NULL, `contradict` INTEGER NOT NULL, `current` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL);
-- table load_sample
CREATE TABLE load_sample (source TEXT NOT NULL, atMs INTEGER NOT NULL, localHour INTEGER NOT NULL, quality TEXT NOT NULL, gridW REAL, volts REAL, amps REAL, pf REAL, inputAt INTEGER, inputW REAL, inputV REAL, residualW REAL, toleranceW REAL, PRIMARY KEY(source,atMs));
-- table maintenance_event
CREATE TABLE `maintenance_event` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `task` TEXT NOT NULL, `atMs` INTEGER NOT NULL, `kind` TEXT NOT NULL, `dueDate` TEXT NOT NULL, `intervalDays` INTEGER NOT NULL, `lastChecked` TEXT NOT NULL, `outcome` TEXT NOT NULL, `reason` TEXT NOT NULL, `note` TEXT NOT NULL, `profile` TEXT NOT NULL);
-- table meter_journal
CREATE TABLE `meter_journal` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `atMs` INTEGER NOT NULL, `kind` TEXT NOT NULL, `meter` INTEGER NOT NULL, `value` INTEGER NOT NULL, `generation` INTEGER NOT NULL, `periodStart` TEXT NOT NULL, `uncertainty` INTEGER NOT NULL);
-- table pump_episode
CREATE TABLE pump_episode (source TEXT NOT NULL, fromMs INTEGER NOT NULL, throughMs INTEGER NOT NULL, revision TEXT NOT NULL, lastW REAL NOT NULL, energyWh REAL NOT NULL, samples INTEGER NOT NULL, toleranceW REAL, PRIMARY KEY(source,fromMs));
-- table pump_training
CREATE TABLE pump_training (source TEXT NOT NULL, label TEXT NOT NULL, fromMs INTEGER NOT NULL, throughMs INTEGER NOT NULL, PRIMARY KEY(source,label));
-- table telemetry
CREATE TABLE "telemetry" (`sourceKey` TEXT NOT NULL, `minute` INTEGER NOT NULL, `source` TEXT NOT NULL, `acV` REAL, `acHz` REAL, `outV` REAL, `loadVA` REAL, `loadW` REAL, `loadPct` REAL, `battV` REAL, `chargeA` REAL, `dischargeA` REAL, `reportedSoc` REAL, `pvV` REAL, `pvW` REAL, `temps` TEXT NOT NULL, `mode` TEXT NOT NULL, `faultCode` TEXT NOT NULL, PRIMARY KEY(`sourceKey`, `minute`));
