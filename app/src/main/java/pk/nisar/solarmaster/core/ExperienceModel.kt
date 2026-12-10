package pk.nisar.solarmaster.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * LAI-01 / LAI-02: how a planning situation becomes a permanent, self-explaining episode. Pure.
 *
 * Features keep both forms the specification asks for: normalised ones for similarity (energy relative to usable capacity, harvest
 * relative to demand, meter headroom relative to demand, season) and the absolute electrical values beside them, so two situations
 * that look alike in ratio but differ in absolute limits are never treated as the same.
 */
object ExperienceModel {
    const val ENGINE_VERSION = "intelligence-1"
    const val POLICY_VERSION = "policy-1"

    enum class Confidence { LOW, MEDIUM, HIGH }

    fun confidence(plan: IntelligencePlan): Confidence = when {
        plan.reserveReasons.any { it in setOf("NIGHT_DEMAND_UNQUALIFIED", "BANK_UNKNOWN") } -> Confidence.LOW
        plan.reserveReasons.any { it in setOf("HARVEST_NOT_LEARNED", "RESERVE_UNCERTAIN", "WEAK_HARVEST_TOMORROW") } -> Confidence.MEDIUM
        else -> Confidence.HIGH
    }

    private fun n(v: Double?) = v?.takeIf { it.isFinite() } ?: JSONObject.NULL

    fun situation(c: PlanningContext): JSONObject = JSONObject()
        .put("atMs", c.atMs).put("nightLowKwh", n(c.nightLowKwh)).put("nightTypicalKwh", n(c.nightTypicalKwh)).put("nightHighKwh", n(c.nightHighKwh))
        .put("nightHours", n(c.nightHours)).put("harvestLowKwh", n(c.harvestLowKwh)).put("harvestKwh", n(c.harvestKwh))
        .put("harvestRemainingTodayKwh", n(c.harvestRemainingTodayKwh)).put("reserveLowPct", n(c.reserveLowPct))
        .put("reserveUncertaintyPct", n(c.reserveUncertaintyPct)).put("bankWh", n(c.bankWh))
        .put("meterRemainingHundredths", JSONArray(c.meterRemaining.map { it ?: JSONObject.NULL })).put("activeMeter", c.activeMeter ?: JSONObject.NULL)
        .put("marginalPaisaPerKwh", c.marginalPaisaPerKwh ?: JSONObject.NULL).put("pump", c.pump.name).put("essentialLoadW", n(c.essentialLoadW))
        .put("intent", c.intent.name).put("recovery", c.recovery?.let { JSONObject().put("active", it.active).put("tierA", it.tierA ?: JSONObject.NULL).put("reason", it.reason) } ?: JSONObject.NULL)
        .put("policy", JSONObject().put("reservePct", c.policy.reservePct).put("runwayFloorPct", c.policy.runwayFloorPct))
        .put("demandCorrection", c.demandCorrection)
        // LAI-FINAL-01: the principles' effect on this plan, so its outcome can be judged against what the plan counted on.
        .put("adjust", JSONObject().put("harvestFactor", c.adjust.harvestFactor).put("recoveryReservePct", c.adjust.recoveryReservePct)
            .put("capacityFactor", c.adjust.capacityFactor).put("budgetHeadroomPct", c.adjust.budgetHeadroomPct).put("costToleranceKwh", c.adjust.costToleranceKwh))

    /** Normalised and absolute features. Missing evidence stays missing (null), never zero. */
    fun features(c: PlanningContext, month: Int): JSONObject {
        val bank = c.bankWh?.takeIf { it > 0 }
        val usableKwh = bank?.let { b -> c.reserveLowPct?.let { (it - c.policy.runwayFloorPct).coerceAtLeast(0.0) * b / 100_000.0 } }
        val night = c.nightHighKwh
        val remaining = c.activeMeter?.let { c.meterRemaining.getOrNull(it) }?.let { it / 100.0 }
        return JSONObject()
            .put("nightOverUsable", n(if (night != null && usableKwh != null && usableKwh > 0) night / usableKwh else null))
            .put("harvestOverNight", n(if (night != null && night > 0) c.harvestLowKwh?.let { it / night } else null))
            .put("headroomOverNight", n(if (night != null && night > 0) remaining?.let { it / night } else null))
            .put("uncertaintyPct", n(c.reserveUncertaintyPct))
            .put("season", season(month))
            .put("abs", JSONObject().put("nightHighKwh", n(night)).put("usableKwh", n(usableKwh)).put("bankWh", n(bank))
                .put("reserveLowPct", n(c.reserveLowPct)).put("meterRemainingKwh", n(remaining)).put("essentialLoadW", n(c.essentialLoadW)))
    }

    /** Pakistan's seasons as they matter for solar and demand. */
    fun season(month: Int) = when (month) { 12, 1, 2 -> "winter"; 3, 4 -> "spring"; 5, 6 -> "summer"; 7, 8, 9 -> "monsoon"; else -> "autumn" }

    fun strategies(plan: IntelligencePlan): JSONArray = JSONArray(plan.outcomes.map { o ->
        JSONObject().put("strategy", o.strategy.name).put("feasible", o.feasible).put("dawnLowPct", n(o.dawnLowPct)).put("gridKwhHigh", n(o.gridKwhHigh))
            .put("meterImpactHundredths", o.meterImpactHundredths ?: JSONObject.NULL).put("costPaisa", o.costPaisa ?: JSONObject.NULL)
            .put("chosen", o.strategy == plan.chosen).put("rejectedBecause", JSONArray(o.blockedBy))
    })

    /**
     * LAI-FINAL-03: the outcome keeps three judgements apart — how good the PREDICTION was, what the BATTERY measurably did, and
     * whether an ACTION was effective (never, while switching is simulated: nothing was carried out) — plus the context evidence
     * that lets the night be understood after raw readings expire ([evidence]: harvest, forecast error, outages, settings).
     */
    fun outcome(o: PlanOutcomeRecord, evidence: JSONObject? = null, battery: JSONObject? = null): JSONObject = PlanOutcomes.encode(o).apply {
        put("prediction", JSONObject().put("demandWithinBand", o.demandWithinBand ?: JSONObject.NULL).put("reserveConservative", o.reserveConservative ?: JSONObject.NULL)
            .put("actualNightKwh", o.actualNightKwh ?: JSONObject.NULL).put("predictedNightHighKwh", o.plan.predictedNightHighKwh)
            .put("dawnErrorPct", if (o.actualDawnPct != null && o.plan.predictedDawnLowPct != null) o.actualDawnPct - o.plan.predictedDawnLowPct else JSONObject.NULL))
        put("battery", battery ?: JSONObject.NULL)
        put("action", JSONObject().put("executed", o.strategyExecuted).put("effectiveness", if (o.strategyExecuted) (if (o.reserveConservative == true) "MET" else if (o.reserveConservative == false) "NOT_MET" else "UNKNOWN") else "NOT_APPLICABLE_SIMULATED"))
        if (evidence != null) put("evidence", evidence)
    }
    fun outcomeStatus(o: PlanOutcomeRecord): String = if (o.reserveComparable) "OBSERVED" else "NOT_COMPARABLE"
}
