-- history.db schema version 2, rebuilt from the migration steps by scripts/schema_history.py. Do not edit.
-- table breaker
CREATE TABLE `breaker` (`epochSec` INTEGER NOT NULL, `importRaw` INTEGER, `closed` INTEGER, `watts` REAL, `volts` REAL, `amps` REAL, `powerFactor` REAL, `faultBits` INTEGER, `prepaidDeci` INTEGER, `quality` TEXT NOT NULL, PRIMARY KEY(`epochSec`));
-- table day_usage
CREATE TABLE `day_usage` (`date` TEXT NOT NULL, `pv` REAL NOT NULL, `pvBatt` REAL NOT NULL, `gridBatt` REAL NOT NULL, `battLoad` REAL NOT NULL, `gridLoad` REAL NOT NULL, `outLoad` REAL NOT NULL, `peakPv` REAL NOT NULL, `peakLoad` REAL NOT NULL, PRIMARY KEY(`date`));
-- table decision
CREATE TABLE `decision` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `time` INTEGER NOT NULL, `intent` TEXT NOT NULL, `action` TEXT NOT NULL, `reasons` TEXT NOT NULL, `actuate` INTEGER NOT NULL, `commissioning` TEXT NOT NULL, `inputs` TEXT NOT NULL);
-- table telemetry
CREATE TABLE `telemetry` (`minute` INTEGER NOT NULL, `source` TEXT NOT NULL, `acV` REAL, `acHz` REAL, `outV` REAL, `loadVA` REAL, `loadW` REAL, `loadPct` REAL, `battV` REAL, `chargeA` REAL, `dischargeA` REAL, `reportedSoc` REAL, `pvV` REAL, `pvW` REAL, `temps` TEXT NOT NULL, `mode` TEXT NOT NULL, `faultCode` TEXT NOT NULL, PRIMARY KEY(`minute`));
