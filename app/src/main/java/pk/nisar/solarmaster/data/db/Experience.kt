package pk.nisar.solarmaster.data.db

import androidx.room.*

/**
 * LAI-01: the permanent experience database. One row per meaningful decision episode: the situation evidence (qualified, with
 * installation and equipment identities and model versions), the decision evidence (strategies considered, local predictions,
 * confidence, any AI consultation and the rules in force), and the outcome evidence once observed. The decision status keeps
 * simulated, predicted, executed and verified apart: a simulated episode can never be recorded as a successful real action.
 * Episodes are self-contained (compact JSON evidence) so they stay explainable after the raw telemetry has expired.
 */
@Entity(tableName = "experience_episode", indices = [Index(value = ["episodeKey"], unique = true), Index(value = ["kind", "startedAt"])])
data class ExperienceEpisode(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    /** Stable identity: installation, kind and start; a repeated write of the same episode is the same row. */
    val episodeKey: String,
    val installation: String,
    val kind: String,
    val startedAt: Long,
    val endedAt: Long?,
    /** Active equipment identities by kind, JSON; and the engine and policy versions that produced the decision. */
    val equipment: String,
    val engineVersion: String,
    val policyVersion: String,
    /** Situation evidence and the features used for similarity (normalised and absolute), JSON. */
    val situation: String,
    val features: String,
    /** Strategies considered with their predicted consequences and why the others were rejected, JSON. */
    val strategies: String,
    val chosen: String?,
    val confidence: String,
    val consultationKey: String?,
    /** Knowledge items the decision relied on, JSON list of key@revision. */
    val knowledgeUsed: String,
    /** SIMULATED, PREDICTED, EXECUTED or VERIFIED. */
    val decisionStatus: String,
    val authority: String,
    val outcome: String?,
    /** PENDING, OBSERVED, NOT_COMPARABLE, VERIFIED or EXPIRED. */
    val outcomeStatus: String,
    /** Whether the intended objective was met; null when it cannot be judged (for example a simulated strategy). */
    val objectiveMet: Boolean?,
    /** Significant episodes are kept permanently; routine traces follow the rolling retention. */
    val permanent: Boolean,
    val createdAt: Long,
    val updatedAt: Long,
)

/**
 * LAI-02 / LAI-12: reusable knowledge, versioned. A revision is never edited in place: a new revision supersedes it, so earlier
 * conclusions stay explainable and an earlier validated strategy can be restored. [status] is the evidence level (AI suggestion,
 * hypothesis, simulation-tested, observed, established, contradicted, retired). [scope] separates general, installation and
 * equipment-specific knowledge (LAI-05).
 */
@Entity(tableName = "knowledge_item", indices = [Index(value = ["knowledgeKey", "revision"], unique = true), Index(value = ["scope", "status"])])
data class KnowledgeItem(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val knowledgeKey: String,
    val revision: Int,
    val scope: String,
    val installation: String?,
    val equipmentEpoch: String?,
    val topic: String,
    val statement: String,
    val parameters: String,
    val applicability: String,
    val status: String,
    val origin: String,
    val provenance: String,
    val support: Int,
    val contradict: Int,
    val current: Boolean,
    val createdAt: Long,
    val updatedAt: Long,
)

/** LAI-03: every AI consultation, its evidence, the provider and model, the validated response and what became of it. */
@Entity(tableName = "ai_consultation", indices = [Index(value = ["requestKey"], unique = true)])
data class AiConsultation(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val requestKey: String,
    val installation: String,
    val trigger: String,
    val schemaVersion: Int,
    val evidence: String,
    val provider: String?,
    val model: String?,
    val response: String?,
    /** PENDING, ACCEPTED_AS_HYPOTHESIS, REJECTED, UNAVAILABLE. */
    val validation: String,
    val validationReason: String,
    val costMicroUsd: Long?,
    val createdAt: Long,
    val answeredAt: Long?,
)

/**
 * LAI-05: one physical equipment epoch (inverter, battery bank, solar array, breaker) with its verified specifications and its own
 * learned parameters, each marked provisional until revalidated. Retiring an epoch never deletes its history.
 */
@Entity(tableName = "equipment_profile", indices = [Index(value = ["kind", "retiredAt"])])
data class EquipmentProfile(
    @PrimaryKey val epochId: String,
    val kind: String,
    val installation: String,
    val startedAt: Long,
    val retiredAt: Long?,
    val predecessor: String?,
    /** Specifications JSON (chemistry, nominal voltage, capacity, ratings, limits) and where they came from. */
    val specs: String,
    val specSource: String,
    /** Learned parameters JSON, each with value, evidence count and status (PROVISIONAL / VALIDATED). */
    val learned: String,
    val updatedAt: Long,
)

@Dao
interface ExperienceDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE) fun insertEpisode(e: ExperienceEpisode): Long
    @Update fun updateEpisode(e: ExperienceEpisode): Int
    @Query("SELECT * FROM experience_episode WHERE episodeKey = :key LIMIT 1") fun episode(key: String): ExperienceEpisode?
    @Query("SELECT * FROM experience_episode WHERE kind = :kind AND installation = :installation ORDER BY startedAt DESC LIMIT :limit")
    fun recent(kind: String, installation: String, limit: Int): List<ExperienceEpisode>
    @Query("SELECT * FROM experience_episode WHERE outcomeStatus = 'PENDING' AND startedAt < :before ORDER BY startedAt LIMIT :limit")
    fun pending(before: Long, limit: Int): List<ExperienceEpisode>
    @Query("SELECT COUNT(*) FROM experience_episode") fun count(): Long

    @Insert(onConflict = OnConflictStrategy.ABORT) fun insertKnowledge(k: KnowledgeItem): Long
    @Query("UPDATE knowledge_item SET current = 0, updatedAt = :at WHERE knowledgeKey = :key AND current = 1") fun retireCurrent(key: String, at: Long): Int
    @Query("UPDATE knowledge_item SET current = 0, updatedAt = :at WHERE knowledgeKey = :key AND installation = :installation AND current = 1")
    fun retireCurrentForInstallation(key:String, installation:String, at:Long):Int
    @Query("SELECT * FROM knowledge_item WHERE knowledgeKey = :key AND current = 1 LIMIT 1") fun currentKnowledge(key: String): KnowledgeItem?
    @Query("SELECT * FROM knowledge_item WHERE knowledgeKey = :key ORDER BY revision") fun knowledgeHistory(key: String): List<KnowledgeItem>
    @Query("SELECT * FROM knowledge_item WHERE current = 1 AND topic = :topic") fun currentByTopic(topic: String): List<KnowledgeItem>
    @Query("SELECT * FROM knowledge_item WHERE current = 1") fun allCurrent(): List<KnowledgeItem>

    @Insert(onConflict = OnConflictStrategy.IGNORE) fun insertConsultation(c: AiConsultation): Long
    @Update fun updateConsultation(c: AiConsultation): Int
    @Query("SELECT * FROM ai_consultation WHERE requestKey = :key LIMIT 1") fun consultation(key: String): AiConsultation?
    @Query("SELECT * FROM ai_consultation ORDER BY createdAt DESC LIMIT :limit") fun consultations(limit: Int): List<AiConsultation>
    @Query("SELECT * FROM ai_consultation WHERE installation = :installation ORDER BY createdAt DESC LIMIT :limit")
    fun consultationsForInstallation(installation:String,limit:Int):List<AiConsultation>

    @Insert(onConflict = OnConflictStrategy.ABORT) fun insertProfile(p: EquipmentProfile)
    @Update fun updateProfile(p: EquipmentProfile): Int
    @Query("SELECT * FROM equipment_profile WHERE kind = :kind AND retiredAt IS NULL LIMIT 1") fun activeProfile(kind: String): EquipmentProfile?
    @Query("SELECT * FROM equipment_profile WHERE kind = :kind ORDER BY startedAt") fun profiles(kind: String): List<EquipmentProfile>
    @Query("SELECT * FROM equipment_profile WHERE kind = :kind AND installation = :installation AND retiredAt IS NULL ORDER BY startedAt DESC, epochId")
    fun activeProfilesForInstallation(kind:String,installation:String):List<EquipmentProfile>
    @Query("SELECT * FROM equipment_profile WHERE kind = :kind AND installation = :installation ORDER BY startedAt")
    fun profilesForInstallation(kind:String,installation:String):List<EquipmentProfile>
    @Query("SELECT * FROM equipment_profile WHERE epochId = :epoch LIMIT 1") fun profileByEpoch(epoch:String):EquipmentProfile?
}

/**
 * LAI-07: a permanent daily summary of trusted minute telemetry, written before any raw minute of that day may be pruned. Coverage
 * is kept so a partial day is never mistaken for a quiet one; missing values stay null.
 */
@Entity(tableName = "daily_summary")
data class DailySummary(
    @PrimaryKey val date: String,
    val minutes: Int,
    val pvKwh: Double?,
    val loadKwh: Double?,
    val chargeAh: Double?,
    val dischargeAh: Double?,
    val battMinV: Double?,
    val battMaxV: Double?,
    val socMin: Double?,
    val socMax: Double?,
    val sources: String,
    val createdAt: Long,
    /**
     * LAI-FINAL-05: how far the figures above can be trusted. VERIFIED: one qualified reading per minute from verified sources of this
     * installation, at least 90 % of the day; PARTIAL: verified but too few minutes for energy totals; UNVERIFIED_ONLY: only
     * unconfirmed sources (kept apart in [unverified], never in the trusted columns); LEGACY: written before this distinction.
     */
    @ColumnInfo(defaultValue = "LEGACY") val quality: String = "LEGACY",
    val installation: String? = null,
    /** The battery bank and inverter epochs the day's readings belong to (battery figures are only meaningful per bank). */
    val batteryEpoch: String? = null,
    val inverterEpochs: String? = null,
    @ColumnInfo(defaultValue = "0") val unverifiedMinutes: Int = 0,
    /** Minutes where equally direct sources disagreed: left out, never averaged. */
    @ColumnInfo(defaultValue = "0") val conflictMinutes: Int = 0,
    /** Rows that arrived for this day after its raw data had already been pruned: counted, archived, never merged into the figures. */
    @ColumnInfo(defaultValue = "0") val lateRows: Int = 0,
    /** Aggregates of unverified-only minutes, JSON, for the owner's information; null when none. */
    val unverified: String? = null,
    @ColumnInfo(defaultValue = "1") val version: Int = 1,
    @ColumnInfo(defaultValue = "0") val updatedAt: Long = 0,
    /** Set once the day's raw readings have been pruned: from then on the summary is final and later arrivals are only counted. */
    @ColumnInfo(defaultValue = "0") val rawPruned: Boolean = false,
)

/**
 * LAI-FINAL-04: change capture for the archive. Triggers on every archived table add (table, rowid) here on INSERT and UPDATE, so an
 * incremental archive carries exactly what changed since the last verified one — including old readings imported late and rows
 * corrected in place — whatever their own timestamps say. Trimmed once both the archive and retention have used the entries.
 */
@Entity(tableName = "archive_change", indices = [Index(value = ["tbl", "seq"])])
data class ArchiveChange(@PrimaryKey(autoGenerate = true) val seq: Long = 0, val tbl: String, val rid: Long)

@Dao
interface RetentionDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE) fun insertSummary(s: DailySummary): Long
    /** LAI-FINAL-05: a re-made summary replaces the earlier one (its version says how often). */
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun putSummary(s: DailySummary): Long
    @Query("SELECT * FROM daily_summary WHERE date = :date") fun summary(date: String): DailySummary?
    @Query("SELECT COUNT(*) FROM daily_summary") fun summaries(): Int
    @Query("SELECT MIN(minute) FROM telemetry") fun firstMinute(): Long?
    @Query("DELETE FROM telemetry WHERE minute < :beforeMinute") fun pruneTelemetry(beforeMinute: Long): Int
    @Query("DELETE FROM breaker WHERE epochSec < :beforeSec") fun pruneBreaker(beforeSec: Long): Int
    @Query("DELETE FROM load_sample WHERE atMs < :beforeMs") fun pruneLoad(beforeMs: Long): Int
    /** Routine HOLD traces only: requests, alerts and anything an interlock touched are significant and stay. */
    @Query("DELETE FROM decision WHERE time < :beforeMs AND action = 'HOLD' AND reasons NOT LIKE '%INTERLOCK%' AND reasons NOT LIKE '%FAULT%'")
    fun pruneRoutineDecisions(beforeMs: Long): Int
    @Query("SELECT COUNT(*) FROM experience_episode WHERE outcomeStatus = 'PENDING' AND startedAt < :beforeMs") fun openEpisodesBefore(beforeMs: Long): Int
}
