package pk.nisar.solarmaster.data

import org.json.JSONObject
import pk.nisar.solarmaster.core.*

/**
 * LAI-02: recalls comparable past episodes for the current situation (on the experience worker, at most every 30 minutes) and
 * keeps the latest assessment for the planner. The planner reads only the bounded demand correction; the assessment's
 * familiarity and reasons drive explanations and, in LAI-03, whether outside help is worth asking for.
 */
object ExperienceRecall {
    /**
     * LAI-FINAL-02: what the cached recall belongs to. Read through the getters below, a recall made for another installation, another
     * battery bank or another solar array is never used: it reads as nothing learned until the next refresh for the equipment in force.
     */
    data class Scope(val installation: String, val battery: String?, val array: String?)
    @Volatile private var scope: Scope? = null
    @Volatile internal var currentScope: () -> Scope = { EquipmentProfiles.epochs().let { Scope(DeviceLinkRepository.installationScope(), it["battery"], it["array"]) } }
    private fun valid() = scope != null && runCatching { scope == currentScope() }.getOrDefault(false)

    @Volatile private var assessmentRaw: SituationAssessment? = null
    @Volatile private var hypothesisRaw: Pair<Int, PlanningHypothesis>? = null
    @Volatile private var principlesRaw: Map<PrincipleKind, Pair<Int, Principle>> = emptyMap()
    val assessment: SituationAssessment? get() = assessmentRaw?.takeIf { valid() }
    /** The usable planning hypothesis for the current battery bank (LAI-03/12): revision and bounded parameters. */
    val hypothesis: Pair<Int, PlanningHypothesis>? get() = hypothesisRaw?.takeIf { valid() }
    /** LAI-FINAL-01: every usable principle for the equipment in force, by kind (revision and bounded values). */
    val principles: Map<PrincipleKind, Pair<Int, Principle>> get() = if (valid()) principlesRaw else emptyMap()
    /** What the planner changes because of them (neutral when nothing applies). */
    fun adjustments(): PlanAdjustments = PlanAdjustments.of(principles.values.map { it.second })
    /** What the planner actually uses. Learned (including AI-suggested) adjustments steer the plan only while the owner has switched this on; the default is off. */
    fun plannerAdjustments(): PlanAdjustments = if (Store.b("ai_plan_adjust", false)) adjustments() else PlanAdjustments()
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
        val sc = currentScope()
        ExperienceRepository.run {
            val month = java.time.Instant.ofEpochMilli(now).atZone(MeterAccounting.zone).monthValue
            val current = CaseFeatures.of(ExperienceModel.features(ctx.copy(demandCorrection = 1.0), month), sc.battery)
            val a = CaseBasedReasoning.assess(current, pastCases(sc.installation))
            val db = ExperienceRepository.database()
            val epochs = mapOf("battery" to sc.battery, "array" to sc.array)
            val all = db?.let { KnowledgeRepository.activeAll(it, epochs,sc.installation) }.orEmpty().mapValues { (_, v) -> v.first.revision to v.second }
            // Only stored when the equipment is still the same as when this recall began.
            if (runCatching { currentScope() == sc }.getOrDefault(false)) {
                assessmentRaw = a; principlesRaw = all
                hypothesisRaw = all[PrincipleKind.NIGHT_DEMAND]?.let { (rev, p) -> rev to PlanningHypothesis(p["demandMarginFactor"], p["extraReservePct"]) }
                scope = sc
            }
        }
    }
    /** The demand correction the planner uses: the larger of what similar nights showed and a validated hypothesis. Never below 1. */
    fun correction(): Double = maxOf(assessment?.demandCorrection ?: 1.0, hypothesis?.second?.demandMarginFactor ?: 1.0).coerceIn(1.0, CaseBasedReasoning.MAX_CORRECTION)
    /** What the plan uses. A validated suggestion (hypothesis, including an AI one) counts only when the owner turned the switch on. What similar nights showed always counts. */
    fun plannerCorrection(): Double = if (Store.b("ai_plan_adjust", false)) correction()
        else (assessment?.demandCorrection ?: 1.0).coerceIn(1.0, CaseBasedReasoning.MAX_CORRECTION)
    fun plannerExtraReservePct(): Double = if (Store.b("ai_plan_adjust", false)) extraReservePct() else 0.0
    fun extraReservePct(): Double = (hypothesis?.second?.extraReservePct ?: 0.0).coerceIn(0.0, 15.0)
    /** For tests and for the outcome bookkeeping. */
    internal fun set(a: SituationAssessment?, h: Pair<Int, PlanningHypothesis>?, p: Map<PrincipleKind, Pair<Int, Principle>> = emptyMap()) {
        assessmentRaw = a; hypothesisRaw = h; principlesRaw = p + (h?.let { mapOf(PrincipleKind.NIGHT_DEMAND to (it.first to Principle(PrincipleKind.NIGHT_DEMAND,
            mapOf("demandMarginFactor" to it.second.demandMarginFactor, "extraReservePct" to it.second.extraReservePct)))) } ?: emptyMap())
        scope = runCatching { currentScope() }.getOrNull()
    }
    /**
     * Forces the next [refresh] (after new knowledge, an equipment change or a restore). What was recalled stays in use until then:
     * the scope check alone keeps it from applying to other equipment, and clearing it would briefly plan with less caution.
     */
    fun invalidate() { lastAt = 0L }
}
