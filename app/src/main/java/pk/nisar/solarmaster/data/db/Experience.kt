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
    @Query("SELECT * FROM knowledge_item WHERE knowledgeKey = :key AND current = 1 LIMIT 1") fun currentKnowledge(key: String): KnowledgeItem?
    @Query("SELECT * FROM knowledge_item WHERE knowledgeKey = :key ORDER BY revision") fun knowledgeHistory(key: String): List<KnowledgeItem>
    @Query("SELECT * FROM knowledge_item WHERE current = 1 AND topic = :topic") fun currentByTopic(topic: String): List<KnowledgeItem>
    @Query("SELECT * FROM knowledge_item WHERE current = 1") fun allCurrent(): List<KnowledgeItem>

    @Insert(onConflict = OnConflictStrategy.IGNORE) fun insertConsultation(c: AiConsultation): Long
    @Update fun updateConsultation(c: AiConsultation): Int
    @Query("SELECT * FROM ai_consultation WHERE requestKey = :key LIMIT 1") fun consultation(key: String): AiConsultation?
    @Query("SELECT * FROM ai_consultation ORDER BY createdAt DESC LIMIT :limit") fun consultations(limit: Int): List<AiConsultation>

    @Insert(onConflict = OnConflictStrategy.ABORT) fun insertProfile(p: EquipmentProfile)
    @Update fun updateProfile(p: EquipmentProfile): Int
    @Query("SELECT * FROM equipment_profile WHERE kind = :kind AND retiredAt IS NULL LIMIT 1") fun activeProfile(kind: String): EquipmentProfile?
    @Query("SELECT * FROM equipment_profile WHERE kind = :kind ORDER BY startedAt") fun profiles(kind: String): List<EquipmentProfile>
}
