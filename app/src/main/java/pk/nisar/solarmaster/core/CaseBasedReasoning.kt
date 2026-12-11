package pk.nisar.solarmaster.core

import org.json.JSONObject

/**
 * LAI-02: situation recognition and reuse of experience. A past episode is a candidate only when it is APPLICABLE — same battery
 * bank epoch for anything about the battery, absolute energy within bounds of today's, a completed outcome — and then ranked by
 * similarity of normalised features and season. Similar ratios with different absolute limits are not the same situation.
 *
 * What is learned is a principle, not a setting: how far real night demand runs above the planned high in comparable situations.
 * That correction can only make the plan MORE conservative (never below 1.0) and is bounded (at most 1.5), so learning improves
 * prediction without ever relaxing a safety rule.
 */
data class CaseFeatures(val nightOverUsable: Double?, val harvestOverNight: Double?, val headroomOverNight: Double?, val uncertaintyPct: Double?,
                        val season: String, val nightHighKwh: Double?, val usableKwh: Double?, val bankWh: Double?, val batteryEpoch: String?) {
    companion object {
        fun of(features: JSONObject, batteryEpoch: String?): CaseFeatures {
            fun d(o: JSONObject, k: String) = if (o.isNull(k)) null else o.optDouble(k).takeIf { it.isFinite() }
            val abs = features.optJSONObject("abs") ?: JSONObject()
            return CaseFeatures(d(features, "nightOverUsable"), d(features, "harvestOverNight"), d(features, "headroomOverNight"), d(features, "uncertaintyPct"),
                features.optString("season"), d(abs, "nightHighKwh"), d(abs, "usableKwh"), d(abs, "bankWh"), batteryEpoch)
        }
    }
}

/** A completed past episode: its features and what was observed. [actualOverPredicted] = actual night kWh / planned high kWh. */
data class PastCase(val key: String, val features: CaseFeatures, val actualOverPredicted: Double?, val reserveConservative: Boolean?, val atMs: Long)

data class CaseMatch(val case: PastCase, val similarity: Double)

enum class Familiarity { FAMILIAR, PARTIAL, UNFAMILIAR }

data class SituationAssessment(val familiarity: Familiarity, val matches: List<CaseMatch>, val demandCorrection: Double, val conflicting: Boolean,
                               val reasons: List<String>) {
    val knowledgeUsed: List<String> get() = matches.map { it.case.key }
}

object CaseBasedReasoning {
    const val MIN_FAMILIAR = 3
    const val MAX_CORRECTION = 1.5
    const val MIN_SIMILARITY = 0.6

    /** Applicability: hard conditions, independent of similarity. */
    fun applicable(now: CaseFeatures, past: CaseFeatures): Boolean {
        if (now.batteryEpoch == null || now.batteryEpoch != past.batteryEpoch) return false          // battery knowledge never crosses banks
        val a = now.nightHighKwh; val b = past.nightHighKwh
        if (a == null || b == null || a <= 0 || b <= 0 || maxOf(a, b) / minOf(a, b) > 1.6) return false   // absolute demand of the same order
        val ua = now.usableKwh; val ub = past.usableKwh
        if (ua != null && ub != null && ua > 0 && ub > 0 && maxOf(ua, ub) / minOf(ua, ub) > 1.6) return false
        return true
    }

    fun similarity(a: CaseFeatures, b: CaseFeatures): Double {
        var weight = 0.0; var sum = 0.0
        fun term(x: Double?, y: Double?, scale: Double, w: Double) { if (x != null && y != null) { weight += w; sum += w * (1.0 - minOf(1.0, kotlin.math.abs(x - y) / scale)) } }
        term(a.nightOverUsable, b.nightOverUsable, 0.5, 3.0)
        term(a.harvestOverNight, b.harvestOverNight, 2.0, 2.0)
        term(a.headroomOverNight, b.headroomOverNight, 20.0, 1.0)
        term(a.uncertaintyPct, b.uncertaintyPct, 20.0, 1.0)
        weight += 1.0; if (a.season == b.season) sum += 1.0
        return if (weight == 0.0) 0.0 else sum / weight
    }

    fun assess(now: CaseFeatures, history: List<PastCase>, limit: Int = 7): SituationAssessment {
        val matches = history.filter { applicable(now, it.features) }
            .map { CaseMatch(it, similarity(now, it.features)) }.filter { it.similarity >= MIN_SIMILARITY }
            .sortedWith(compareByDescending<CaseMatch> { it.similarity }.thenByDescending { it.case.atMs }).take(limit)
        val ratios = matches.mapNotNull { it.case.actualOverPredicted?.takeIf { r -> r.isFinite() && r > 0 } }
        // Conflict: comparable cases disagree strongly about how demand behaves (some far below plan, some far above).
        val conflicting = ratios.size >= MIN_FAMILIAR && ratios.any { it > 1.15 } && ratios.any { it < 0.7 }
        val correction = if (ratios.size < MIN_FAMILIAR) 1.0 else ratios.sorted()[((ratios.size - 1) * 0.9).toInt()].coerceIn(1.0, MAX_CORRECTION)
        val reasons = ArrayList<String>()
        val familiarity = when {
            matches.size >= MIN_FAMILIAR && !conflicting -> Familiarity.FAMILIAR
            matches.isNotEmpty() -> Familiarity.PARTIAL.also { reasons += if (conflicting) "SIMILAR_CASES_DISAGREE" else "FEW_SIMILAR_CASES" }
            else -> Familiarity.UNFAMILIAR.also { reasons += if (history.isEmpty()) "NO_EXPERIENCE_YET" else "NO_APPLICABLE_EXPERIENCE" }
        }
        if (correction > 1.0) reasons += "DEMAND_RAN_ABOVE_PLAN_IN_SIMILAR_NIGHTS"
        return SituationAssessment(familiarity, matches, if (conflicting) maxOf(correction, 1.0) else correction, conflicting, reasons)
    }
}
