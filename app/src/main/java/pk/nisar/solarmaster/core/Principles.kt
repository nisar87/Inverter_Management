package pk.nisar.solarmaster.core

import org.json.JSONObject

/**
 * LAI-FINAL-01 / LAI-FINAL-02: reusable, evidence-qualified planning principles.
 *
 * A principle is knowledge, never a command: a statement plus a few bounded numbers that change what the planner PREDICTS or how it
 * RANKS options that are already safe. None of them can operate equipment, change a charging current, widen an electrical limit or
 * relax a safety rule:
 *  - every parameter has fixed bounds and a neutral value (no effect);
 *  - the reserve, demand, solar, recovery and capacity principles can only move the plan in the cautious direction;
 *  - the grid-budget and economic principles only choose among strategies that already passed every safety test.
 *
 * Each principle also says how it travels when equipment changes ([Transfer]): its statement is always general knowledge; its
 * numbers are carried to new equipment only where physics allows, recalculated from the new verified specification ([transfer]).
 */
enum class Transfer {
    /** About the household or the meter: unchanged by any equipment replacement. */
    HOUSEHOLD,
    /** About battery behaviour of one chemistry family: kept for a new bank of the same family (re-expressed for its capacity), revalidated otherwise. */
    BATTERY_FAMILY,
    /** About one physical bank: never transferred as fact. */
    BATTERY_BANK,
    /** About one solar array: kept across battery and inverter changes, revalidated when the array changes. */
    ARRAY,
}

data class Param(val name: String, val min: Double, val max: Double, val neutral: Double)

enum class PrincipleKind(val key: String, val topic: String, val transfer: Transfer, val epochKind: String?, val params: List<Param>, val title: String) {
    NIGHT_DEMAND("night-plan-hypothesis", "reserve-planning", Transfer.HOUSEHOLD, "battery",
        listOf(Param("demandMarginFactor", 1.0, 1.5, 1.0), Param("extraReservePct", 0.0, 15.0, 0.0)), "Night demand and reserve"),
    SOLAR_RELIANCE("principle-solar-reliance", "solar-contribution", Transfer.ARRAY, "array",
        listOf(Param("harvestFactor", 0.5, 1.0, 1.0)), "How much of tomorrow's expected solar to count on"),
    CHARGE_RECOVERY("principle-charge-recovery", "charging-recovery", Transfer.BATTERY_FAMILY, "battery",
        listOf(Param("recoveryReservePct", 0.0, 15.0, 0.0)), "Extra reserve while the battery is recovering"),
    USABLE_CAPACITY("principle-usable-capacity", "equipment-performance", Transfer.BATTERY_BANK, "battery",
        listOf(Param("capacityFactor", 0.6, 1.0, 1.0)), "Share of the bank's energy to plan with"),
    GRID_BUDGET("principle-grid-budget", "grid-utilization", Transfer.HOUSEHOLD, null,
        listOf(Param("budgetHeadroomPct", 0.0, 30.0, 0.0)), "Meter allowance to keep in hand"),
    ECONOMIC("principle-economic", "economic-optimisation", Transfer.HOUSEHOLD, null,
        listOf(Param("costToleranceKwh", 0.0, 1.0, 0.0)), "When cost decides between safe options");

    companion object { fun ofKey(key: String) = values().firstOrNull { it.key == key } }
}

data class Principle(val kind: PrincipleKind, val values: Map<String, Double>) {
    init {
        require(values.keys == kind.params.map { it.name }.toSet())
        kind.params.forEach { p -> require(values.getValue(p.name).let { it.isFinite() && it in p.min..p.max }) }
    }
    operator fun get(name: String) = values.getValue(name)
    fun json(): JSONObject = JSONObject().apply { values.forEach { (k, v) -> put(k, v) } }
    /** Within [tolerance] of the parameter range of [other] on every parameter (for recognising a known mistake). */
    fun near(other: Principle, tolerance: Double = 0.05) = kind == other.kind &&
        kind.params.all { p -> kotlin.math.abs(get(p.name) - other[p.name]) <= (p.max - p.min) * tolerance }
    val neutral get() = kind.params.all { values.getValue(it.name) == it.neutral }
    companion object {
        fun of(kind: PrincipleKind, j: JSONObject): Principle? = runCatching { Principle(kind, kind.params.associate { it.name to j.getDouble(it.name) }) }.getOrNull()
        fun neutral(kind: PrincipleKind) = Principle(kind, kind.params.associate { it.name to it.neutral })
    }
}

/** What the validated principles change in one plan. Neutral values change nothing. */
data class PlanAdjustments(
    val harvestFactor: Double = 1.0, val recoveryReservePct: Double = 0.0, val capacityFactor: Double = 1.0,
    val budgetHeadroomPct: Double = 0.0, val costToleranceKwh: Double = 0.0,
) {
    companion object {
        fun of(ps: Collection<Principle>): PlanAdjustments {
            fun v(k: PrincipleKind, n: String) = ps.firstOrNull { it.kind == k }?.get(n)
            return PlanAdjustments(v(PrincipleKind.SOLAR_RELIANCE, "harvestFactor") ?: 1.0, v(PrincipleKind.CHARGE_RECOVERY, "recoveryReservePct") ?: 0.0,
                v(PrincipleKind.USABLE_CAPACITY, "capacityFactor") ?: 1.0, v(PrincipleKind.GRID_BUDGET, "budgetHeadroomPct") ?: 0.0,
                v(PrincipleKind.ECONOMIC, "costToleranceKwh") ?: 0.0)
        }
    }
}

/** A specification change as the transfer rules see it. */
data class EquipmentChange(val epochKind: String, val oldChemistryFamily: String?, val newChemistryFamily: String?, val oldNominalWh: Double?, val newNominalWh: Double?)

object PrincipleTransfer {
    data class Result(val principle: Principle?, val revalidate: Boolean, val note: String)

    /**
     * How one usable principle of the old equipment applies to the new. Returns the principle re-expressed for the new
     * specification (or null when it does not carry over as numbers) and whether it must be validated again before use.
     *  - HOUSEHOLD numbers are about the home: they carry over; reserve expressed as a share of the bank is converted through energy
     *    (the same kWh of margin on the new bank), capped at the bound.
     *  - BATTERY_FAMILY numbers carry over (converted the same way) only within the same chemistry family, and are revalidated.
     *  - BATTERY_BANK numbers never carry over: they described the old bank.
     *  - ARRAY numbers carry over across battery and inverter changes; a new array starts again.
     * The principle's statement is general knowledge and stays available as context in every case.
     */
    fun transfer(p: Principle, change: EquipmentChange): Result {
        fun pctOnNewBank(pct: Double, max: Double): Double {
            val o = change.oldNominalWh; val n = change.newNominalWh
            if (o == null || n == null || o <= 0 || n <= 0) return pct
            return (pct * o / n).coerceIn(0.0, max)
        }
        return when (p.kind.transfer) {
            Transfer.HOUSEHOLD -> if (p.kind == PrincipleKind.NIGHT_DEMAND && change.epochKind == "battery")
                Result(Principle(p.kind, mapOf("demandMarginFactor" to p["demandMarginFactor"], "extraReservePct" to pctOnNewBank(p["extraReservePct"], 15.0))), false,
                    "Household demand margin kept; the extra reserve is the same energy on the new bank.")
                else Result(p, false, "Household knowledge: unchanged by the equipment change.")
            Transfer.BATTERY_FAMILY -> when {
                change.epochKind != "battery" -> Result(p, false, "Not affected by this equipment change.")
                change.oldChemistryFamily != null && change.oldChemistryFamily == change.newChemistryFamily ->
                    Result(Principle(p.kind, mapOf("recoveryReservePct" to pctOnNewBank(p["recoveryReservePct"], 15.0))), true,
                        "Same chemistry family: carried over for the new capacity, to be validated on the new bank.")
                else -> Result(null, true, "Different chemistry: the old bank's recovery behaviour does not apply; it must be learned again.")
            }
            Transfer.BATTERY_BANK -> if (change.epochKind == "battery") Result(null, true, "Described the old bank only; kept as its history.")
                else Result(p, false, "Not affected by this equipment change.")
            Transfer.ARRAY -> if (change.epochKind == "array") Result(null, true, "Described the old solar array; the new one is learned again.")
                else Result(p, false, "The solar array is unchanged.")
        }
    }
}

/** What a principle is tested against: saved nights for replay, and issued forecasts against what was then measured. */
data class ValidationEvidence(val days: List<ReplayDay>?, val bankWh: Double, val policy: Policy,
                              /** (forecast low harvest issued the day before, measured harvest) per finished day. */
                              val forecasts: List<Pair<Double, Double>> = emptyList())

/**
 * LAI-FINAL-01: the local optimiser evaluates every principle itself, deterministically, before the planner may use it. An AI reply
 * is never evidence. Each kind has its own test:
 *  - NIGHT_DEMAND, CHARGE_RECOVERY, USABLE_CAPACITY: chronological replay of saved nights through the real planner; it must not add
 *    a single unsafe night and must not make the planner needlessly cautious on many more nights;
 *  - SOLAR_RELIANCE: issued forecasts against measured harvest; it must reduce the days on which the plan counted on more solar
 *    than came, without discarding much solar that did come;
 *  - GRID_BUDGET, ECONOMIC: they only rank options that already passed every safety test, so replay must show the safety figures
 *    unchanged; their benefit is then observed, not assumed.
 */
object PrincipleValidation {
    const val MIN_FORECAST_DAYS = 14
    const val MIN_RECOVERY_NIGHTS = 3
    const val MAX_SOLAR_DISCARD_KWH = 2.0

    fun evaluate(p: Principle, ev: ValidationEvidence): Pair<KnowledgeStatus, String> {
        val days = ev.days
        fun replay(adjust: PlanAdjustments, correction: Double = 1.0, policy: Policy = ev.policy) = PlanReplay.run(days!!, ev.bankWh, policy, correction, adjust)
        return when (p.kind) {
            PrincipleKind.NIGHT_DEMAND -> {
                if (days == null) return KnowledgeStatus.HYPOTHESIS to "No saved nights to test it on yet."
                val (ok, why) = KnowledgeValidation.simulate(replay(PlanAdjustments()), replay(PlanAdjustments(), p["demandMarginFactor"], ev.policy.copy(reservePct = ev.policy.reservePct + p["extraReservePct"])))
                verdict(ok, why, days.size)
            }
            PrincipleKind.CHARGE_RECOVERY -> {
                if (days == null) return KnowledgeStatus.HYPOTHESIS to "No saved nights to test it on yet."
                val recovering = days.count { (it.duskReservePct ?: 100.0) < PlanReplay.RECOVERING_BELOW_PCT }
                if (recovering < MIN_RECOVERY_NIGHTS) return KnowledgeStatus.HYPOTHESIS to "Only $recovering saved nights with the battery still recovering at dusk; at least $MIN_RECOVERY_NIGHTS are needed."
                val (ok, why) = KnowledgeValidation.simulate(replay(PlanAdjustments()), replay(PlanAdjustments(recoveryReservePct = p["recoveryReservePct"])))
                verdict(ok, "$why ($recovering recovering nights)", days.size)
            }
            PrincipleKind.USABLE_CAPACITY -> {
                if (days == null) return KnowledgeStatus.HYPOTHESIS to "No saved nights to test it on yet."
                val (ok, why) = KnowledgeValidation.simulate(replay(PlanAdjustments()), replay(PlanAdjustments(capacityFactor = p["capacityFactor"])))
                verdict(ok, why, days.size)
            }
            PrincipleKind.SOLAR_RELIANCE -> {
                val f = p["harvestFactor"]; val fc = ev.forecasts
                if (fc.size < MIN_FORECAST_DAYS) return KnowledgeStatus.HYPOTHESIS to "Only ${fc.size} days with an issued forecast and a measured harvest; $MIN_FORECAST_DAYS are needed."
                val overBase = fc.count { (low, actual) -> low > actual }
                val overTested = fc.count { (low, actual) -> low * f > actual }
                val discard = fc.sumOf { (low, actual) -> (minOf(actual, low) - minOf(actual, low * f)).coerceAtLeast(0.0) } / fc.size
                when {
                    overBase == 0 -> KnowledgeStatus.REJECTED to "The forecast was never above the measured harvest on ${fc.size} days: counting on less solar would only cost energy."
                    overTested >= overBase -> KnowledgeStatus.REJECTED to "It would not have reduced the days the plan counted on too much solar ($overTested vs $overBase of ${fc.size})."
                    discard > MAX_SOLAR_DISCARD_KWH -> KnowledgeStatus.REJECTED to "It would have ignored ${"%.1f".format(discard)} kWh of real solar a day on average."
                    else -> KnowledgeStatus.SIMULATION_TESTED to "On ${fc.size} days the plan would have counted on too much solar on $overTested days instead of $overBase, " +
                        "ignoring ${"%.1f".format(discard)} kWh of real solar a day on average."
                }
            }
            PrincipleKind.GRID_BUDGET, PrincipleKind.ECONOMIC -> {
                if (days == null) return KnowledgeStatus.HYPOTHESIS to "No saved nights to test it on yet."
                val adj = if (p.kind == PrincipleKind.GRID_BUDGET) PlanAdjustments(budgetHeadroomPct = p["budgetHeadroomPct"]) else PlanAdjustments(costToleranceKwh = p["costToleranceKwh"])
                val base = replay(PlanAdjustments()); val tested = replay(adj)
                when {
                    tested.evaluated < 14 -> KnowledgeStatus.HYPOTHESIS to "Too few replayable nights (${tested.evaluated}) to test it."
                    tested.unsafeNights != base.unsafeNights -> KnowledgeStatus.REJECTED to "It changed the safety outcome of saved nights, which a ranking rule must never do."
                    else -> KnowledgeStatus.SIMULATION_TESTED to "Replayed on ${tested.evaluated} saved nights: it only ranks options already safe; unsafe nights unchanged (${tested.unsafeNights}). The replay has no meter balance or tariff, so this shows safety only, NOT a saving."
                }
            }
        }
    }

    private fun verdict(ok: Boolean, why: String, n: Int): Pair<KnowledgeStatus, String> =
        (if (ok) KnowledgeStatus.SIMULATION_TESTED else if (why.startsWith("Too few")) KnowledgeStatus.HYPOTHESIS else KnowledgeStatus.REJECTED) to why
}

/**
 * LAI-FINAL-03: defensible drift detection for knowledge in use. Each measured night that used a revision either supported it or
 * contradicted it. A revision has drifted when its recent record is clearly worse than its earlier record: at least [MIN_RECENT]
 * recent outcomes, at least half of them contradictions, and the recent contradiction rate at least twice the earlier one (or the
 * earlier record clean). Drift does not delete anything: the revision stops being used and is reassessed on current evidence.
 */
object KnowledgeDrift {
    const val RECENT = 8
    const val MIN_RECENT = 6

    data class Verdict(val drifted: Boolean, val recentContradictions: Int, val recent: Int, val earlierRate: Double?)

    /** [supported] in time order: true = the night supported the knowledge. */
    fun assess(supported: List<Boolean>): Verdict {
        val recent = supported.takeLast(RECENT); val earlier = supported.dropLast(recent.size)
        val rc = recent.count { !it }
        val er = if (earlier.size >= 4) earlier.count { !it }.toDouble() / earlier.size else null
        val rate = if (recent.isEmpty()) 0.0 else rc.toDouble() / recent.size
        val drifted = recent.size >= MIN_RECENT && rc * 2 >= recent.size && (er == null || er == 0.0 || rate >= 2 * er)
        return Verdict(drifted, rc, recent.size, er)
    }
}

/**
 * LAI-FINAL-01: measured reasons to consult during the day, beyond the evening plan. Each needs enough finished days, so a single
 * odd day never spends the allowance.
 */
object DaytimeSignals {
    /** Equipment performance: measured harvest clearly below the issued low forecast on most recent days. */
    data class SolarShortfall(val judged: Int, val shortfall: Int, val meanLow: Double, val meanActual: Double) {
        val ratio get() = if (meanLow > 0) meanActual / meanLow else 1.0
    }
    fun solarShortfall(lowVsMeasured: List<Pair<Double, Double>>, days: Int = 7): SolarShortfall? {
        val recent = lowVsMeasured.takeLast(days).filter { it.first > 0.5 }
        if (recent.size < 5) return null
        val short = recent.count { (low, actual) -> actual < low * 0.9 }
        return SolarShortfall(recent.size, short, recent.map { it.first }.average(), recent.map { it.second }.average()).takeIf { short >= (recent.size * 4 + 6) / 7 }
    }

    /**
     * Improvement opportunity: replay of recent saved nights shows the plan kept the grid on, needlessly, on at least 30 % of nights,
     * and no battery night was unsafe. Outside interpretation may find a validated way to be less cautious — which the local
     * optimiser will still have to confirm on the same replay before anything changes.
     */
    data class Opportunity(val evaluated: Int, val tooCautious: Int, val unsafe: Int) { val share get() = if (evaluated == 0) 0.0 else tooCautious.toDouble() / evaluated }
    fun opportunity(r: PlanReplayReport): Opportunity? =
        Opportunity(r.evaluated, r.cautiousNights, r.unsafeNights).takeIf { it.evaluated >= 14 && it.unsafe == 0 && it.share >= 0.3 }
}
