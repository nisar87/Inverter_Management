package pk.nisar.solarmaster.data

import org.json.JSONObject
import pk.nisar.solarmaster.core.*

/**
 * LAI-02: recalls comparable past episodes for the current situation (on the experience worker, at most every 30 minutes) and
 * keeps the latest assessment for the planner. The planner reads only the bounded demand correction; the assessment's
 * familiarity and reasons drive explanations and, in LAI-03, whether outside help is worth asking for.
 */
object ExperienceRecall {
    @Volatile var assessment: SituationAssessment? = null; private set
    @Volatile private var lastAt = 0L
    const val REFRESH_MS = 30 * 60_000L

    fun pastCases(installation: String, limit: Int = 300): List<PastCase> {
        val db = ExperienceRepository.database() ?: return emptyList()
        return db.experience().recent("NIGHT_PLAN", installation, limit).mapNotNull { e ->
            val out = e.outcome?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return@mapNotNull null
            val battery = JSONObject(e.equipment).let { if (it.isNull("battery")) null else it.getString("battery") }
            val predicted = JSONObject(e.situation).optDouble("nightHighKwh", Double.NaN)
            val actual = if (out.isNull("actualNightKwh")) Double.NaN else out.getDouble("actualNightKwh")
            PastCase(e.episodeKey, CaseFeatures.of(JSONObject(e.features), battery),
                (actual / predicted).takeIf { it.isFinite() && predicted > 0 },
                if (out.isNull("reserveConservative")) null else out.getBoolean("reserveConservative"), e.startedAt)
        }
    }

    /** Recomputes for [ctx] when due. Never blocks the caller. */
    fun refresh(ctx: PlanningContext, now: Long) {
        if (now - lastAt < REFRESH_MS) return
        lastAt = now
        val installation = DeviceLinkRepository.installationScope()
        ExperienceRepository.run {
            val month = java.time.Instant.ofEpochMilli(now).atZone(MeterAccounting.zone).monthValue
            val current = CaseFeatures.of(ExperienceModel.features(ctx.copy(demandCorrection = 1.0), month), EquipmentProfiles.batteryEpoch())
            assessment = CaseBasedReasoning.assess(current, pastCases(installation))
        }
    }
    fun correction(): Double = assessment?.demandCorrection?.coerceIn(1.0, CaseBasedReasoning.MAX_CORRECTION) ?: 1.0
}
