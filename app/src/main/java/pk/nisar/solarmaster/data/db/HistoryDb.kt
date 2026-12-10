package pk.nisar.solarmaster.data.db

import android.content.Context
import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Database
import androidx.room.Entity
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Insert
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import pk.nisar.solarmaster.core.TelemetrySample
import pk.nisar.solarmaster.data.DayUsage
import java.util.concurrent.Executors

@Entity(tableName = "day_usage")
data class DayRow(
    @PrimaryKey val date: String,
    val pv: Double, val pvBatt: Double, val gridBatt: Double, val battLoad: Double,
    val gridLoad: Double, val outLoad: Double, val peakPv: Double, val peakLoad: Double
) {
    fun toUsage() = DayUsage(date, pv, pvBatt, gridBatt, battLoad, gridLoad, outLoad, peakPv, peakLoad)
}

fun DayUsage.toRow() = DayRow(date, pv, pvBatt, gridBatt, battLoad, gridLoad, outLoad, peakPv, peakLoad)

@Dao
interface DayDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsert(rows: List<DayRow>)

    @Query("SELECT * FROM day_usage ORDER BY date DESC")
    fun all(): List<DayRow>

    @Query("SELECT COUNT(*) FROM day_usage")
    fun count(): Int
}

/**
 * One minute of inverter data from one history source ([HistorySourceRow]). The same minute can be stored once per source, so
 * readings from different equipment never overwrite each other. [source] is the kind of reading (import, live_verified_v3, …).
 */
@Entity(tableName = "telemetry", primaryKeys = ["sourceKey", "minute"])
data class TelemetryRow(
    val sourceKey: String, val minute: Long, val source: String,
    val acV: Double?, val acHz: Double?, val outV: Double?, val loadVA: Double?, val loadW: Double?, val loadPct: Double?,
    val battV: Double?, val chargeA: Double?, val dischargeA: Double?, val reportedSoc: Double?,
    val pvV: Double?, val pvW: Double?, val temps: String, val mode: String, val faultCode: String
)

/** One reading from the whole-house breaker. The counter is the raw integer in hundredths of a kWh. */
@Entity(tableName = "breaker", primaryKeys = ["sourceKey", "epochSec"])
data class BreakerRow(
    val sourceKey: String, val epochSec: Long, val importRaw: Long?, val closed: Boolean?, val watts: Double?, val volts: Double?,
    val amps: Double?, val powerFactor: Double?, val faultBits: Long?, val prepaidDeci: Long?, val quality: String
)

/** What the controller would decide, and why. Written in simulation mode as well as in real operation. */
@Entity(tableName = "decision")
data class DecisionRow(
    @PrimaryKey(autoGenerate = true) val id: Long, val time: Long, val intent: String, val action: String,
    val reasons: String, val actuate: Boolean, val commissioning: String, val inputs: String
)

@Dao
interface TelemetryDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insert(rows: List<TelemetryRow>): List<Long>

    @Query("SELECT COUNT(*) FROM telemetry")
    fun count(): Int

    @Query("SELECT MIN(minute) FROM telemetry")
    fun first(): Long?

    @Query("SELECT MAX(minute) FROM telemetry")
    fun last(): Long?

    /** Readings of the given sources only. Callers pass [History.trustedInverterKeys]; there is deliberately no unscoped range. */
    @Query("SELECT * FROM telemetry WHERE sourceKey IN (:keys) AND minute >= :from AND minute < :to ORDER BY minute")
    fun rangeFor(keys: List<String>, from: Long, to: Long): List<TelemetryRow>

    @Delete fun delete(rows: List<TelemetryRow>): Int

    @Query("SELECT MAX(minute) FROM telemetry WHERE sourceKey IN (:keys)")
    fun lastFor(keys: List<String>): Long?

    @Query("SELECT sourceKey, COUNT(*) AS rowCount, MIN(minute) AS firstMinute, MAX(minute) AS lastMinute FROM telemetry GROUP BY sourceKey")
    fun perSource(): List<SourceCount>
}

data class SourceCount(val sourceKey: String, val rowCount: Int, val firstMinute: Long, val lastMinute: Long)

@Dao
interface BreakerDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsert(row: BreakerRow)

    @Query("SELECT * FROM breaker ORDER BY epochSec DESC LIMIT :n")
    fun latest(n: Int): List<BreakerRow>

    @Query("SELECT * FROM breaker WHERE epochSec >= :from ORDER BY epochSec")
    fun since(from: Long): List<BreakerRow>

    @Query("SELECT * FROM breaker WHERE sourceKey IN (:keys) AND epochSec >= :from AND epochSec < :to ORDER BY epochSec")
    fun rangeFor(keys: List<String>, from: Long, to: Long): List<BreakerRow>
    @Insert(onConflict = OnConflictStrategy.IGNORE) fun insert(rows: List<BreakerRow>): List<Long>
    @Delete fun delete(rows: List<BreakerRow>): Int
}

@Dao
interface DecisionDao {
    @Insert
    fun add(row: DecisionRow)

    @Query("SELECT * FROM decision ORDER BY time DESC LIMIT :n")
    fun latest(n: Int): List<DecisionRow>

    @Query("DELETE FROM decision WHERE time < :before")
    fun prune(before: Long)
}

/** Version 1 to 2 only adds tables. Nothing existing is touched, so no data is lost on upgrade. */
object HistoryMigrations {
    val V1_V2 = listOf(
        "CREATE TABLE IF NOT EXISTS `telemetry` (`minute` INTEGER NOT NULL, `source` TEXT NOT NULL, `acV` REAL, `acHz` REAL, `outV` REAL, `loadVA` REAL, `loadW` REAL, `loadPct` REAL, `battV` REAL, `chargeA` REAL, `dischargeA` REAL, `reportedSoc` REAL, `pvV` REAL, `pvW` REAL, `temps` TEXT NOT NULL, `mode` TEXT NOT NULL, `faultCode` TEXT NOT NULL, PRIMARY KEY(`minute`))",
        "CREATE TABLE IF NOT EXISTS `breaker` (`epochSec` INTEGER NOT NULL, `importRaw` INTEGER, `closed` INTEGER, `watts` REAL, `volts` REAL, `amps` REAL, `powerFactor` REAL, `faultBits` INTEGER, `prepaidDeci` INTEGER, `quality` TEXT NOT NULL, PRIMARY KEY(`epochSec`))",
        "CREATE TABLE IF NOT EXISTS `decision` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `time` INTEGER NOT NULL, `intent` TEXT NOT NULL, `action` TEXT NOT NULL, `reasons` TEXT NOT NULL, `actuate` INTEGER NOT NULL, `commissioning` TEXT NOT NULL, `inputs` TEXT NOT NULL)"
    )
    val V2_V3 = listOf(
        "CREATE TABLE IF NOT EXISTS `meter_journal` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `atMs` INTEGER NOT NULL, `kind` TEXT NOT NULL, `meter` INTEGER NOT NULL, `value` INTEGER NOT NULL, `generation` INTEGER NOT NULL, `periodStart` TEXT NOT NULL, `uncertainty` INTEGER NOT NULL)",
        "CREATE INDEX IF NOT EXISTS `index_meter_journal_kind_atMs` ON `meter_journal` (`kind`, `atMs`)",
        "CREATE INDEX IF NOT EXISTS `index_meter_journal_kind_meter_id` ON `meter_journal` (`kind`, `meter`, `id`)"
    )
    val V3_V4 = listOf(
        "CREATE TABLE IF NOT EXISTS `maintenance_event` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `task` TEXT NOT NULL, `atMs` INTEGER NOT NULL, `kind` TEXT NOT NULL, `dueDate` TEXT NOT NULL, `intervalDays` INTEGER NOT NULL, `lastChecked` TEXT NOT NULL, `outcome` TEXT NOT NULL, `reason` TEXT NOT NULL, `note` TEXT NOT NULL, `profile` TEXT NOT NULL)",
        "CREATE INDEX IF NOT EXISTS `index_maintenance_event_task_id` ON `maintenance_event` (`task`, `id`)"
    )
    val V4_V5 = listOf(
        "CREATE TABLE IF NOT EXISTS pump_training (source TEXT NOT NULL, label TEXT NOT NULL, fromMs INTEGER NOT NULL, throughMs INTEGER NOT NULL, PRIMARY KEY(source,label))",
        "CREATE TABLE IF NOT EXISTS load_sample (source TEXT NOT NULL, atMs INTEGER NOT NULL, localHour INTEGER NOT NULL, quality TEXT NOT NULL, gridW REAL, volts REAL, amps REAL, pf REAL, inputAt INTEGER, inputW REAL, inputV REAL, residualW REAL, toleranceW REAL, PRIMARY KEY(source,atMs))",
        "CREATE INDEX IF NOT EXISTS index_load_sample_source_localHour_atMs ON load_sample(source,localHour,atMs)"
    )
    val V5_V6 = "CREATE TABLE IF NOT EXISTS pump_episode (source TEXT NOT NULL, fromMs INTEGER NOT NULL, throughMs INTEGER NOT NULL, revision TEXT NOT NULL, lastW REAL NOT NULL, energyWh REAL NOT NULL, samples INTEGER NOT NULL, PRIMARY KEY(source,fromMs))"
    val V6_V7 = "CREATE TABLE IF NOT EXISTS inverter_operation (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, generation TEXT NOT NULL, time INTEGER NOT NULL, source TEXT NOT NULL, setting TEXT NOT NULL, oldValue TEXT NOT NULL, requested TEXT NOT NULL, dataAge INTEGER NOT NULL, state TEXT NOT NULL, note TEXT NOT NULL)"
    val V7_V8 = listOf(
        "ALTER TABLE pump_episode ADD COLUMN toleranceW REAL",
        "CREATE TABLE IF NOT EXISTS demand_event (source TEXT NOT NULL, fromMs INTEGER NOT NULL, throughMs INTEGER NOT NULL, peakW REAL NOT NULL, referenceW REAL NOT NULL, referenceDays INTEGER NOT NULL, acknowledged INTEGER NOT NULL, PRIMARY KEY(source,fromMs))"
    )
    val V8_V9 = listOf(
        "CREATE TABLE IF NOT EXISTS confirmed_bill (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, meter INTEGER NOT NULL, revision INTEGER NOT NULL, previousId INTEGER, savedAt INTEGER NOT NULL, provenance TEXT NOT NULL, readingDate TEXT NOT NULL, units INTEGER NOT NULL, amount INTEGER NOT NULL, previous INTEGER, current INTEGER, classification TEXT NOT NULL, fpa INTEGER, taxes INTEGER, fees INTEGER, subsidy INTEGER)",
        "CREATE UNIQUE INDEX IF NOT EXISTS index_confirmed_bill_meter_readingDate_revision ON confirmed_bill(meter,readingDate,revision)"
    )
    val V9_V10 = listOf(
        "CREATE TABLE IF NOT EXISTS bill_meter_identity (slot INTEGER NOT NULL, consumerHash TEXT NOT NULL, referenceHash TEXT NOT NULL, serialHash TEXT NOT NULL, consumerSuffix TEXT NOT NULL, serialSuffix TEXT NOT NULL, registeredAt INTEGER NOT NULL, PRIMARY KEY(slot))",
        "CREATE UNIQUE INDEX IF NOT EXISTS index_bill_meter_identity_consumerHash ON bill_meter_identity(consumerHash)",
        "CREATE UNIQUE INDEX IF NOT EXISTS index_bill_meter_identity_referenceHash ON bill_meter_identity(referenceHash)",
        "CREATE UNIQUE INDEX IF NOT EXISTS index_bill_meter_identity_serialHash ON bill_meter_identity(serialHash)"
    )
    val V10_V11 = listOf(
        "CREATE TABLE IF NOT EXISTS equipment_asset (assetId TEXT NOT NULL, kind TEXT NOT NULL, activeKind TEXT, label TEXT NOT NULL, purchasedOn TEXT, installedOn TEXT, warrantyUntil TEXT, purchaseCost INTEGER, createdAt INTEGER NOT NULL, revision INTEGER NOT NULL, retiredOn TEXT, replacedById TEXT, PRIMARY KEY(assetId))",
        "CREATE UNIQUE INDEX IF NOT EXISTS index_equipment_asset_activeKind ON equipment_asset(activeKind)",
        "CREATE TABLE IF NOT EXISTS equipment_record (id TEXT NOT NULL, assetId TEXT NOT NULL, type TEXT NOT NULL, date TEXT NOT NULL, note TEXT NOT NULL, cost INTEGER, relatedIssueId TEXT, recordedAt INTEGER NOT NULL, PRIMARY KEY(id), FOREIGN KEY(assetId) REFERENCES equipment_asset(assetId) ON UPDATE NO ACTION ON DELETE RESTRICT)",
        "CREATE INDEX IF NOT EXISTS index_equipment_record_assetId ON equipment_record(assetId)",
        "CREATE UNIQUE INDEX IF NOT EXISTS index_equipment_record_relatedIssueId ON equipment_record(relatedIssueId)"
    )
    /** Operation identity, installation scope and authority generation captured before any lease or send (AUD-03). */
    val V11_V12 = listOf(
        "ALTER TABLE inverter_operation ADD COLUMN opId TEXT",
        "ALTER TABLE inverter_operation ADD COLUMN scope TEXT",
        "ALTER TABLE inverter_operation ADD COLUMN authorityGen INTEGER"
    )
    /**
     * Identity-bound history (AUD-04). Every existing reading is copied, unchanged, into a "legacy" source marked UNVERIFIED: it stays
     * visible but does not enter learning or safety calculations until the owner confirms it came from the current equipment.
     * Rows are keyed by (source, time), so readings from different equipment at the same instant can no longer collide.
     */
    val V12_V13 = listOf(
        "CREATE TABLE IF NOT EXISTS `history_source` (`sourceKey` TEXT NOT NULL, `kind` TEXT NOT NULL, `origin` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, " +
            "`credentialRef` TEXT, `equipmentEpoch` INTEGER NOT NULL, `continuity` TEXT NOT NULL, `note` TEXT NOT NULL, PRIMARY KEY(`sourceKey`))",
        "INSERT OR IGNORE INTO history_source(sourceKey,kind,origin,createdAt,credentialRef,equipmentEpoch,continuity,note) " +
            "VALUES('legacy-inverter','inverter','legacy',0,NULL,1,'UNVERIFIED','Recorded before equipment identity was kept')",
        "INSERT OR IGNORE INTO history_source(sourceKey,kind,origin,createdAt,credentialRef,equipmentEpoch,continuity,note) " +
            "VALUES('legacy-breaker','breaker','legacy',0,NULL,1,'UNVERIFIED','Recorded before equipment identity was kept')",
        "CREATE TABLE IF NOT EXISTS `telemetry_v13` (`sourceKey` TEXT NOT NULL, `minute` INTEGER NOT NULL, `source` TEXT NOT NULL, `acV` REAL, `acHz` REAL, " +
            "`outV` REAL, `loadVA` REAL, `loadW` REAL, `loadPct` REAL, `battV` REAL, `chargeA` REAL, `dischargeA` REAL, `reportedSoc` REAL, `pvV` REAL, " +
            "`pvW` REAL, `temps` TEXT NOT NULL, `mode` TEXT NOT NULL, `faultCode` TEXT NOT NULL, PRIMARY KEY(`sourceKey`, `minute`))",
        "INSERT INTO telemetry_v13 SELECT 'legacy-inverter',minute,source,acV,acHz,outV,loadVA,loadW,loadPct,battV,chargeA,dischargeA,reportedSoc,pvV,pvW,temps,mode,faultCode FROM telemetry",
        "DROP TABLE telemetry",
        "ALTER TABLE telemetry_v13 RENAME TO telemetry",
        "CREATE TABLE IF NOT EXISTS `breaker_v13` (`sourceKey` TEXT NOT NULL, `epochSec` INTEGER NOT NULL, `importRaw` INTEGER, `closed` INTEGER, `watts` REAL, " +
            "`volts` REAL, `amps` REAL, `powerFactor` REAL, `faultBits` INTEGER, `prepaidDeci` INTEGER, `quality` TEXT NOT NULL, PRIMARY KEY(`sourceKey`, `epochSec`))",
        "INSERT INTO breaker_v13 SELECT 'legacy-breaker',epochSec,importRaw,closed,watts,volts,amps,powerFactor,faultBits,prepaidDeci,quality FROM breaker",
        "DROP TABLE breaker",
        "ALTER TABLE breaker_v13 RENAME TO breaker"
    )
    /** The equipment identity each inverter operation was aimed at (CP1-02). Earlier operations keep NULL: unknown, never guessed. */
    val V13_V14 = listOf("ALTER TABLE inverter_operation ADD COLUMN equipmentId TEXT")
    /** FINAL-05: the authority and billing account each bill was confirmed under, stored in the bill's own transaction. */
    val V14_V15 = listOf("CREATE TABLE IF NOT EXISTS `bill_authority` (`billId` INTEGER NOT NULL, `authority` TEXT NOT NULL, `accountEpoch` TEXT, PRIMARY KEY(`billId`))")
    /** LAI-01: permanent experience, versioned knowledge, AI consultations and equipment profiles. Additive; nothing existing changes. */
    val V15_V16 = listOf(
        "CREATE TABLE IF NOT EXISTS `experience_episode` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `episodeKey` TEXT NOT NULL, `installation` TEXT NOT NULL, `kind` TEXT NOT NULL, `startedAt` INTEGER NOT NULL, `endedAt` INTEGER, `equipment` TEXT NOT NULL, `engineVersion` TEXT NOT NULL, `policyVersion` TEXT NOT NULL, `situation` TEXT NOT NULL, `features` TEXT NOT NULL, `strategies` TEXT NOT NULL, `chosen` TEXT, `confidence` TEXT NOT NULL, `consultationKey` TEXT, `knowledgeUsed` TEXT NOT NULL, `decisionStatus` TEXT NOT NULL, `authority` TEXT NOT NULL, `outcome` TEXT, `outcomeStatus` TEXT NOT NULL, `objectiveMet` INTEGER, `permanent` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL)",
        "CREATE UNIQUE INDEX IF NOT EXISTS `index_experience_episode_episodeKey` ON `experience_episode` (`episodeKey`)",
        "CREATE INDEX IF NOT EXISTS `index_experience_episode_kind_startedAt` ON `experience_episode` (`kind`, `startedAt`)",
        "CREATE TABLE IF NOT EXISTS `knowledge_item` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `knowledgeKey` TEXT NOT NULL, `revision` INTEGER NOT NULL, `scope` TEXT NOT NULL, `installation` TEXT, `equipmentEpoch` TEXT, `topic` TEXT NOT NULL, `statement` TEXT NOT NULL, `parameters` TEXT NOT NULL, `applicability` TEXT NOT NULL, `status` TEXT NOT NULL, `origin` TEXT NOT NULL, `provenance` TEXT NOT NULL, `support` INTEGER NOT NULL, `contradict` INTEGER NOT NULL, `current` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL)",
        "CREATE UNIQUE INDEX IF NOT EXISTS `index_knowledge_item_knowledgeKey_revision` ON `knowledge_item` (`knowledgeKey`, `revision`)",
        "CREATE INDEX IF NOT EXISTS `index_knowledge_item_scope_status` ON `knowledge_item` (`scope`, `status`)",
        "CREATE TABLE IF NOT EXISTS `ai_consultation` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `requestKey` TEXT NOT NULL, `installation` TEXT NOT NULL, `trigger` TEXT NOT NULL, `schemaVersion` INTEGER NOT NULL, `evidence` TEXT NOT NULL, `provider` TEXT, `model` TEXT, `response` TEXT, `validation` TEXT NOT NULL, `validationReason` TEXT NOT NULL, `costMicroUsd` INTEGER, `createdAt` INTEGER NOT NULL, `answeredAt` INTEGER)",
        "CREATE UNIQUE INDEX IF NOT EXISTS `index_ai_consultation_requestKey` ON `ai_consultation` (`requestKey`)",
        "CREATE TABLE IF NOT EXISTS `equipment_profile` (`epochId` TEXT NOT NULL, `kind` TEXT NOT NULL, `installation` TEXT NOT NULL, `startedAt` INTEGER NOT NULL, `retiredAt` INTEGER, `predecessor` TEXT, `specs` TEXT NOT NULL, `specSource` TEXT NOT NULL, `learned` TEXT NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`epochId`))",
        "CREATE INDEX IF NOT EXISTS `index_equipment_profile_kind_retiredAt` ON `equipment_profile` (`kind`, `retiredAt`)",
        "CREATE TABLE IF NOT EXISTS `daily_summary` (`date` TEXT NOT NULL, `minutes` INTEGER NOT NULL, `pvKwh` REAL, `loadKwh` REAL, `chargeAh` REAL, `dischargeAh` REAL, `battMinV` REAL, `battMaxV` REAL, `socMin` REAL, `socMax` REAL, `sources` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, PRIMARY KEY(`date`))",
    )
    /** LAI-FINAL-04/05: archive change capture, and the quality, installation and equipment of each permanent daily summary. */
    val V16_V17 = listOf(
        "CREATE TABLE IF NOT EXISTS `archive_change` (`seq` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `tbl` TEXT NOT NULL, `rid` INTEGER NOT NULL)",
        "CREATE INDEX IF NOT EXISTS `index_archive_change_tbl_seq` ON `archive_change` (`tbl`, `seq`)",
        "ALTER TABLE `daily_summary` ADD COLUMN `quality` TEXT NOT NULL DEFAULT 'LEGACY'",
        "ALTER TABLE `daily_summary` ADD COLUMN `installation` TEXT",
        "ALTER TABLE `daily_summary` ADD COLUMN `batteryEpoch` TEXT",
        "ALTER TABLE `daily_summary` ADD COLUMN `inverterEpochs` TEXT",
        "ALTER TABLE `daily_summary` ADD COLUMN `unverifiedMinutes` INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE `daily_summary` ADD COLUMN `conflictMinutes` INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE `daily_summary` ADD COLUMN `lateRows` INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE `daily_summary` ADD COLUMN `unverified` TEXT",
        "ALTER TABLE `daily_summary` ADD COLUMN `version` INTEGER NOT NULL DEFAULT 1",
        "ALTER TABLE `daily_summary` ADD COLUMN `updatedAt` INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE `daily_summary` ADD COLUMN `rawPruned` INTEGER NOT NULL DEFAULT 0",
    )
    val MIGRATION_16_17 = object : Migration(16,17) {
        override fun migrate(db: SupportSQLiteDatabase) { V16_V17.forEach { db.execSQL(it) } }
    }
    val MIGRATION_15_16 = object : Migration(15,16) {
        override fun migrate(db: SupportSQLiteDatabase) { V15_V16.forEach { db.execSQL(it) } }
    }
    val MIGRATION_14_15 = object : Migration(14,15) {
        override fun migrate(db: SupportSQLiteDatabase) { V14_V15.forEach { db.execSQL(it) } }
    }
    val MIGRATION_13_14 = object : Migration(13,14) {
        override fun migrate(db: SupportSQLiteDatabase) { V13_V14.forEach { db.execSQL(it) } }
    }
    val MIGRATION_12_13 = object : Migration(12,13) {
        override fun migrate(db: SupportSQLiteDatabase) { V12_V13.forEach { db.execSQL(it) } }
    }
    val MIGRATION_11_12 = object : Migration(11,12) {
        override fun migrate(db: SupportSQLiteDatabase) { V11_V12.forEach { db.execSQL(it) } }
    }
    val MIGRATION_10_11 = object : Migration(10,11) {
        override fun migrate(db: SupportSQLiteDatabase) { V10_V11.forEach { db.execSQL(it) } }
    }
    val MIGRATION_9_10 = object : Migration(9,10) {
        override fun migrate(db: SupportSQLiteDatabase) { V9_V10.forEach { db.execSQL(it) } }
    }
    val MIGRATION_8_9 = object : Migration(8,9) {
        override fun migrate(db: SupportSQLiteDatabase) { V8_V9.forEach { db.execSQL(it) } }
    }
    val MIGRATION_7_8 = object : Migration(7, 8) {
        override fun migrate(db: SupportSQLiteDatabase) { V7_V8.forEach { db.execSQL(it) } }
    }
    val MIGRATION_6_7 = object : Migration(6, 7) {
        override fun migrate(db: SupportSQLiteDatabase) { db.execSQL(V6_V7) }
    }
    val MIGRATION_5_6 = object : Migration(5, 6) {
        override fun migrate(db: SupportSQLiteDatabase) { db.execSQL(V5_V6) }
    }
    val MIGRATION_4_5 = object : Migration(4, 5) {
        override fun migrate(db: SupportSQLiteDatabase) { V4_V5.forEach { db.execSQL(it) } }
    }
    val MIGRATION_3_4 = object : Migration(3, 4) {
        override fun migrate(db: SupportSQLiteDatabase) { V3_V4.forEach { db.execSQL(it) } }
    }
    val MIGRATION_2_3 = object : Migration(2, 3) {
        override fun migrate(db: SupportSQLiteDatabase) { V2_V3.forEach { db.execSQL(it) } }
    }
    val MIGRATION_1_2 = object : Migration(1, 2) {
        override fun migrate(db: SupportSQLiteDatabase) { for (q in V1_V2) db.execSQL(q) }
    }
}

@Database(entities = [HistorySourceRow::class, DayRow::class, TelemetryRow::class, BreakerRow::class, DecisionRow::class, MeterJournalRow::class, MaintenanceRow::class, LoadSample::class, PumpTraining::class, PumpEpisode::class, InverterOperation::class, DemandEvent::class, BillRecord::class, BillMeterIdentityRow::class, EquipmentAssetRow::class, EquipmentRecordRow::class, BillAuthorityRow::class, ExperienceEpisode::class, KnowledgeItem::class, AiConsultation::class, EquipmentProfile::class, DailySummary::class, ArchiveChange::class], version = 17, exportSchema = true)
abstract class HistoryDatabase : RoomDatabase() {
    abstract fun bills(): BillDao
    abstract fun billAuthority(): BillAuthorityDao
    abstract fun experience(): ExperienceDao
    abstract fun retention(): RetentionDao
    abstract fun billIdentities(): BillMeterIdentityDao
    abstract fun equipmentBook(): EquipmentBookDao
    abstract fun operations(): OperationDao
    abstract fun loads(): LoadSampleDao
    abstract fun days(): DayDao
    abstract fun sources(): HistorySourceDao
    abstract fun telemetry(): TelemetryDao
    abstract fun breaker(): BreakerDao
    abstract fun decisions(): DecisionDao
    abstract fun meterJournal(): MeterJournalDao
    abstract fun maintenance(): MaintenanceDao
}

/**
 * Long-term history of daily energy figures. The provider only keeps recent days; this keeps everything the app has seen. */
object History {
    private var db: HistoryDatabase? = null
    private val io = Executors.newSingleThreadExecutor()

    @Synchronized
    fun init(ctx: Context) {
        if (db == null) db = Room.databaseBuilder(ctx.applicationContext, HistoryDatabase::class.java, "history.db").addMigrations(HistoryMigrations.MIGRATION_1_2, HistoryMigrations.MIGRATION_2_3, HistoryMigrations.MIGRATION_3_4, HistoryMigrations.MIGRATION_4_5, HistoryMigrations.MIGRATION_5_6, HistoryMigrations.MIGRATION_6_7, HistoryMigrations.MIGRATION_7_8, HistoryMigrations.MIGRATION_8_9, HistoryMigrations.MIGRATION_9_10, HistoryMigrations.MIGRATION_10_11, HistoryMigrations.MIGRATION_11_12, HistoryMigrations.MIGRATION_12_13, HistoryMigrations.MIGRATION_13_14, HistoryMigrations.MIGRATION_14_15, HistoryMigrations.MIGRATION_15_16, HistoryMigrations.MIGRATION_16_17)
            .addCallback(object : RoomDatabase.Callback() { override fun onOpen(db: SupportSQLiteDatabase) { ChangeCapture.install(db) } }).build()
    }

    internal fun meterDatabase(): HistoryDatabase? = db

    /** Saves in the background so callers are never slowed down. */
    fun save(list: List<DayUsage>) {
        val d = db ?: return
        if (list.isEmpty()) return
        io.execute { try { d.days().upsert(list.map { it.toRow() }) } catch (e: Exception) { } }
    }

    /** Must be called off the main thread. */
    fun all(): List<DayUsage> = try { db?.days()?.all()?.map { it.toUsage() } ?: emptyList() } catch (e: Exception) { emptyList() }

    private val zone = java.time.ZoneId.of("Asia/Karachi")
    fun minuteOf(t: java.time.LocalDateTime): Long = t.atZone(zone).toEpochSecond() / 60

    fun toRow(s: TelemetrySample, source: String, sourceKey: String) = TelemetryRow(sourceKey, minuteOf(s.time), source, s.acV, s.acHz, s.outV, s.loadVA, s.loadW, s.loadPct,
        s.battV, s.chargeA, s.dischargeA, s.reportedSoc, s.pvV, s.pvW, s.temps, s.mode, s.faultCode)

    /**
     * Inverter readings that may enter learning and safety calculations (AUD-04): only trusted sources (see [HistorySources]),
     * and one row per minute, preferring live over imported over legacy readings. Must run off the main thread.
     */
    fun trusted(database: HistoryDatabase, from: Long, to: Long): List<TelemetryRow> {
        val keys = HistorySources.trusted(database, pk.nisar.solarmaster.core.HistoryIdentity.INVERTER)
        if (keys.isEmpty()) return emptyList()
        val origin = database.sources().all().associate { it.sourceKey to it.model().origin }
        return pk.nisar.solarmaster.core.HistoryIdentity.dedupe(database.telemetry().rangeFor(keys, from, to), { it.minute },
            { origin[it.sourceKey] ?: pk.nisar.solarmaster.core.SourceOrigin.LEGACY }, { fingerprint(it) })
    }

    /**
     * LAI-05: household readings (demand) across equipment epochs; see [pk.nisar.solarmaster.core.HistoryIdentity.household].
     * One row per minute, preferring live over imported over legacy. Off the main thread.
     */
    fun household(database: HistoryDatabase, from: Long, to: Long): List<TelemetryRow> {
        val keys = HistorySources.household(database, pk.nisar.solarmaster.core.HistoryIdentity.INVERTER)
        if (keys.isEmpty()) return emptyList()
        val origin = database.sources().all().associate { it.sourceKey to it.model().origin }
        return pk.nisar.solarmaster.core.HistoryIdentity.dedupe(database.telemetry().rangeFor(keys, from, to), { it.minute },
            { origin[it.sourceKey] ?: pk.nisar.solarmaster.core.SourceOrigin.LEGACY }, { fingerprint(it) })
    }

    /** LAI-07: every stored reading, any source, one per minute; used only to write permanent summaries before raw data is pruned. */
    fun everything(database: HistoryDatabase, from: Long, to: Long): List<TelemetryRow> {
        val all = database.sources().all()
        val keys = all.filter { it.kind == pk.nisar.solarmaster.core.HistoryIdentity.INVERTER }.map { it.sourceKey }
        if (keys.isEmpty()) return emptyList()
        val origin = all.associate { it.sourceKey to it.model().origin }
        return pk.nisar.solarmaster.core.HistoryIdentity.dedupe(database.telemetry().rangeFor(keys, from, to), { it.minute },
            { origin[it.sourceKey] ?: pk.nisar.solarmaster.core.SourceOrigin.LEGACY }, { fingerprint(it) })
    }

    /** Last trusted minute, or null. */
    fun trustedLast(database: HistoryDatabase): Long? =
        HistorySources.trusted(database, pk.nisar.solarmaster.core.HistoryIdentity.INVERTER).takeIf { it.isNotEmpty() }?.let { database.telemetry().lastFor(it) }

    /** Result of storing samples: new minutes, readings already held, and minutes that conflict with readings already imported. */
    data class Stored(val added: Int, val alreadyThere: Int, val conflicts: Int = 0, val refused: String? = null)

    fun fingerprint(r: TelemetryRow) = r.copy(sourceKey = "", source = "").toString()

    /**
     * CP1-05. One owner import: idempotent, bounded and recoverable. The source key is the content identity, so an interrupted import
     * finishes, and a repeated one adds nothing, when the same file is imported again. Run off the main thread.
     */
    fun storeSamples(list: List<TelemetrySample>, source: String): Stored {
        val d = db ?: return Stored(0, 0, refused = "History storage is unavailable")
        if (list.size > pk.nisar.solarmaster.core.ImportPlan.MAX_READINGS)
            return Stored(0, 0, refused = "The file holds more than a year of minutes; import it in parts")
        val kind = pk.nisar.solarmaster.core.HistoryIdentity.INVERTER
        return try {
            val epoch = HistorySources.syncEpoch(kind)
            val draft = list.map { toRow(it, source, "") }
            val key = pk.nisar.solarmaster.core.ImportPlan.identity(kind, epoch, draft.map { it.minute to fingerprint(it) })
            HistorySources.beginImport(d, kind, key)
            val imports = HistorySources.importKeys(d, kind, epoch)
            if (draft.isEmpty()) return Stored(0, 0)
            val from = draft.minOf { it.minute }; val to = draft.maxOf { it.minute }
            val existing = HashMap<Long, String>()
            if (imports.isNotEmpty()) d.telemetry().rangeFor(imports, from, to).forEach { existing.putIfAbsent(it.minute, fingerprint(it)) }
            val plan = pk.nisar.solarmaster.core.ImportPlan.plan(draft, existing, { it.minute }, { fingerprint(it) })
            var added = 0
            for (chunk in plan.insert.chunked(1000))
                added += d.runInTransaction(java.util.concurrent.Callable { d.telemetry().insert(chunk.map { it.copy(sourceKey = key) }).count { it != -1L } })
            HistorySources.finishImport(d, key, plan.insert.size, plan.conflicts)
            Stored(added, plan.duplicates + (plan.insert.size - added), plan.conflicts)
        } catch (e: Exception) { Stored(0, 0, refused = "The import stopped; importing the same file again completes it") }
    }

    /** One live reading. Stored under its own minute; a minute that is already there is left alone. */
    fun saveLive(s: pk.nisar.solarmaster.data.Status) {
        val d = db ?: return
        val vendorZone = runCatching { java.time.ZoneId.of(pk.nisar.solarmaster.data.Store.s("vendor_zone", "Asia/Karachi")) }.getOrDefault(zone)
        val observed=pk.nisar.solarmaster.core.SharedMinuteCodec.fromStatus(s,vendorZone) ?:return
        val key = HistorySources.liveKey(d, pk.nisar.solarmaster.core.HistoryIdentity.INVERTER)
        val row=TelemetryRow(key,observed.minute,"live_verified_v3",observed.acV,observed.acHz,observed.outV,
            observed.loadVA,observed.loadW,observed.loadPct,observed.battV,observed.chargeA,observed.dischargeA,
            observed.reportedSoc,observed.pvV,observed.pvW,observed.temps?.joinToString(",").orEmpty(),
            observed.mode.orEmpty(),observed.faultCode.orEmpty())
        // Engine calls this on Dispatchers.IO; save before the simulation consumes the history.
        d.telemetry().insert(listOf(row))
    }

    fun forecastSamples(from: Long, to: Long): List<pk.nisar.solarmaster.core.PvMinute> =
        db?.let { trusted(it, from, to) }?.filter { it.source in setOf("import","live_verified_v2","live_verified_v3") }
            ?.map { pk.nisar.solarmaster.core.PvMinute(it.minute,it.pvW) } ?: emptyList()

    fun batterySamples(from: Long, to: Long): List<pk.nisar.solarmaster.core.BatteryMinute> {
        val database = db ?: error("Telemetry storage unavailable")
        return trusted(database, from, to).filter { it.source in setOf("import","live_verified_v2","live_verified_v3") }
            .map { pk.nisar.solarmaster.core.BatteryMinute(it.minute,it.battV,it.chargeA,it.dischargeA,it.reportedSoc) }
    }

    fun telemetryCount(): Int = try { db?.telemetry()?.count() ?: 0 } catch (e: Exception) { 0 }
    fun telemetrySpan(): Pair<Long, Long>? = try { val d = db?.telemetry(); val a = d?.first(); val b = d?.last(); if (a != null && b != null) a to b else null } catch (e: Exception) { null }

    /** Stored under the breaker's current live source; [row]'s own sourceKey is ignored. */
    fun saveBreaker(row: BreakerRow) { val d = db ?: return; d.breaker().upsert(row.copy(sourceKey = HistorySources.liveKey(d, pk.nisar.solarmaster.core.HistoryIdentity.BREAKER))) }
    fun addDecision(row: DecisionRow) {
        val d = db ?: return
        io.execute { try { d.decisions().add(row) } catch (e: Exception) { } }   // LAI-07: no age-based prune here; see RetentionRepository
    }
    fun decisions(n: Int): List<DecisionRow> = try { db?.decisions()?.latest(n) ?: emptyList() } catch (e: Exception) { emptyList() }
    fun breakerLatest(n: Int): List<BreakerRow> = try { db?.breaker()?.latest(n) ?: emptyList() } catch (e: Exception) { emptyList() }
}
