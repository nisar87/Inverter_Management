package pk.nisar.solarmaster.core

/**
 * FINAL-01 / AUD-09: the unified decision intelligence. Pure: no clock, network or storage; every input is source-bound evidence
 * built once per tick ([PlanningContext]) from the same snapshot the engine and interlocks use.
 *
 * Order of authority, never reversed by economics:
 *  1. Safety interlocks and equipment protection (pump evidence, open cause, faults, clock, authority).
 *  2. The owner's persistent manual intent (Keep ON / Keep OFF).
 *  3. Validated battery protection: the conservative backup requirement and runway.
 *  4. Meter budgets, then grid energy, then (only when verified) cost.
 * When cost is unavailable the comparison continues deterministically without prices.
 * Learned solar harvest is used only as learned harvest; reference potential never stands in for it (unknown = conservative).
 */
data class PlanningContext(
    val atMs: Long,
    /** Next night: learned demand band (kWh) from qualified completed nights; null when not qualified. */
    val nightLowKwh: Double?, val nightTypicalKwh: Double?, val nightHighKwh: Double?, val nightHours: Double?,
    /** Tomorrow's LEARNED harvest band (kWh); null when not learned (reference potential is deliberately not accepted here). */
    val harvestLowKwh: Double?, val harvestKwh: Double?,
    /** Today's remaining expected harvest (learned), kWh; null when unknown. */
    val harvestRemainingTodayKwh: Double?,
    val reserveLowPct: Double?, val reserveUncertaintyPct: Double?, val bankWh: Double?,
    /** Remaining allowance per meter (hundredths of kWh) and which meter is active. */
    val meterRemaining: List<Long?>, val activeMeter: Int?,
    /** Verified conditional marginal price (paisa per kWh) for the active meter's next units; null when not verified. */
    val marginalPaisaPerKwh: Long?,
    val pump: PumpEvidence, val essentialLoadW: Double?, val intent: Intent,
    /** Adaptive AC-return charging recovery (B03) scenario, simulation only. */
    val recovery: RecoveryAdvice?,
    val policy: Policy = Policy(),
    /**
     * LAI-02: how far real night demand has run above the planned high in comparable past situations (case-based learning).
     * Only ever raises the planned demand (clamped to 1.0 … 1.5); it can never relax a reserve or a safety rule.
     */
    val demandCorrection: Double = 1.0,
    /** LAI-FINAL-01: what validated principles change; neutral by default. Bounded again here, whatever the caller passed. */
    val adjust: PlanAdjustments = PlanAdjustments(),
) {
    /** The bank energy the plan counts on: only ever reduced by a validated capacity principle. */
    val effectiveBankWh: Double? get() = bankWh?.let { it * adjust.capacityFactor.takeIf { f -> f.isFinite() }.let { f -> (f ?: 1.0).coerceIn(0.6, 1.0) } }
    private val solar get() = adjust.harvestFactor.takeIf { it.isFinite() }.let { (it ?: 1.0).coerceIn(0.5, 1.0) }
    /** Tomorrow's low harvest and today's remaining harvest the plan counts on: only ever reduced by a validated solar principle. */
    val effectiveHarvestLowKwh: Double? get() = harvestLowKwh?.let { it * solar }
    val effectiveHarvestRemainingTodayKwh: Double? get() = harvestRemainingTodayKwh?.let { it * solar }
    /** The night's high demand the plan uses: the learned band, raised by the learned correction. */
    val plannedNightHighKwh: Double? get() = nightHighKwh?.let { it * demandCorrection.takeIf { c -> c.isFinite() }.let { c -> (c ?: 1.0).coerceIn(1.0, 1.5) } }
}

/** What the B03 recovery scenario says now (from [AdaptiveChargeRecovery]); advice only, never a command. */
data class RecoveryAdvice(val active: Boolean, val tierA: Int?, val reason: String, val reassessAtMs: Long?)

enum class Strategy { GRID_ON, SOLAR_BATTERY_THROUGH_NIGHT, SOLAR_BATTERY_THEN_GRID }

data class StrategyOutcome(
    val strategy: Strategy,
    val feasible: Boolean,
    /** Conservative (low) battery level expected at dawn, percent; null when unknown. */
    val dawnLowPct: Double?,
    /** Grid energy this strategy expects to draw before dawn, kWh (high-demand case). */
    val gridKwhHigh: Double?,
    /** Effect on the active meter's remaining allowance (hundredths, negative = consumed). */
    val meterImpactHundredths: Long?,
    /** Conditional cost in paisa; null when no verified price. */
    val costPaisa: Long?,
    val blockedBy: List<String>
)

data class IntelligencePlan(
    val requiredReservePct: Double,
    val reserveReasons: List<String>,
    val outcomes: List<StrategyOutcome>,
    val chosen: Strategy?,
    val why: String,
    val recovery: RecoveryAdvice?
)

object IntelligenceEngine {
    /** Margin added for each unit of uncertainty the evidence carries, percent. */
    const val UNKNOWN_DEMAND_MARGIN_PCT = 15.0
    const val UNKNOWN_HARVEST_MARGIN_PCT = 8.0
    const val MAX_RESERVE_PCT = 90.0

    /**
     * Conservative backup requirement for tonight: the runway floor, plus the HIGH learned night demand as a share of the bank, plus
     * the share tomorrow's LOW learned harvest may fail to cover by mid-morning. Unknown inputs add explicit margins instead of zero.
     */
    fun requiredReserve(c: PlanningContext): Pair<Double, List<String>> {
        val p = c.policy; val reasons = mutableListOf("BASE")
        var pct = p.reservePct
        val bank = c.effectiveBankWh?.takeIf { it > 0 && it.isFinite() }
        if (bank == null) { reasons += "BANK_UNKNOWN"; return maxOf(pct, (pct + UNKNOWN_DEMAND_MARGIN_PCT).coerceAtMost(MAX_RESERVE_PCT)) to reasons }
        val night = c.plannedNightHighKwh?.takeIf { it.isFinite() && it >= 0 }
        if (night == null) { pct += UNKNOWN_DEMAND_MARGIN_PCT; reasons += "NIGHT_DEMAND_UNQUALIFIED" }
        else {
            val need = p.runwayFloorPct + night * 1000.0 / bank * 100.0
            if (need > pct) { pct = need; reasons += "NIGHT_DEMAND_HIGH" }
        }
        val harvestLow = c.effectiveHarvestLowKwh
        when {
            harvestLow == null -> { pct += UNKNOWN_HARVEST_MARGIN_PCT; reasons += "HARVEST_NOT_LEARNED" }
            night != null && harvestLow < night -> { pct += UNKNOWN_HARVEST_MARGIN_PCT; reasons += "WEAK_HARVEST_TOMORROW" }
        }
        // LAI-FINAL-01: a validated recovery principle keeps more in hand while the battery is still recovering.
        val recoveryExtra = c.adjust.recoveryReservePct.takeIf { it.isFinite() }?.coerceIn(0.0, 15.0) ?: 0.0
        if (c.recovery?.active == true && recoveryExtra > 0) { pct += recoveryExtra; reasons += "RECOVERY_LEARNED" }
        if ((c.reserveUncertaintyPct ?: Double.POSITIVE_INFINITY) > p.maxReserveUncertaintyPct) reasons += "RESERVE_UNCERTAIN"
        return maxOf(p.reservePct, pct.coerceAtMost(MAX_RESERVE_PCT)) to reasons   // never throws; never below the approved minimum (audit A13)
    }

    private fun dawnLow(c: PlanningContext): Double? {
        val bank = c.effectiveBankWh?.takeIf { it > 0 } ?: return null
        val low = c.reserveLowPct ?: return null
        val night = c.plannedNightHighKwh ?: return null
        val gain = (c.effectiveHarvestRemainingTodayKwh ?: 0.0).coerceAtLeast(0.0)    // only learned remaining harvest; unknown counts as none
        return low + (gain - night) * 1000.0 / bank * 100.0
    }

    fun compare(c: PlanningContext): List<StrategyOutcome> {
        val p = c.policy
        val (need, _) = requiredReserve(c)
        val dawn = dawnLow(c)
        val night = c.plannedNightHighKwh
        fun meterImpact(kwh: Double?) = kwh?.let { -(it * 100).toLong() }
        fun cost(kwh: Double?) = if (kwh == null) null else c.marginalPaisaPerKwh?.let { (it * kwh).toLong() }
        val safetyBlocks = mutableListOf<String>()
        if (c.pump != PumpEvidence.CLEAR) safetyBlocks += "PUMP_EVIDENCE_" + c.pump.name
        if (c.reserveLowPct == null) safetyBlocks += "RESERVE_UNKNOWN"
        if (c.nightHighKwh == null) safetyBlocks += "NIGHT_DEMAND_UNQUALIFIED"

        val gridOn = StrategyOutcome(Strategy.GRID_ON, true, c.reserveLowPct, night, meterImpact(night), cost(night), emptyList())
        val throughBlocks = safetyBlocks.toMutableList()
        if (dawn == null || dawn < p.runwayFloorPct) throughBlocks += "DAWN_BELOW_FLOOR"
        if ((c.reserveLowPct ?: 0.0) < need) throughBlocks += "BELOW_REQUIRED_RESERVE"
        val through = StrategyOutcome(Strategy.SOLAR_BATTERY_THROUGH_NIGHT, throughBlocks.isEmpty(), dawn, 0.0, 0L, if (c.marginalPaisaPerKwh != null) 0L else null, throughBlocks)
        // Battery until the conservative requirement is reached, then grid: draws only the shortfall.
        val usableKwh = c.effectiveBankWh?.let { b -> c.reserveLowPct?.let { (it - need).coerceAtLeast(0.0) * b / 100_000.0 } }
        val shortfall = if (night == null || usableKwh == null) null else (night - usableKwh).coerceAtLeast(0.0)
        val thenBlocks = safetyBlocks.toMutableList()
        // Nothing to use above the safe reserve: this is not a battery option at all.
        if ((c.reserveLowPct ?: 0.0) <= need) thenBlocks += "BELOW_REQUIRED_RESERVE"
        val then = StrategyOutcome(Strategy.SOLAR_BATTERY_THEN_GRID, thenBlocks.isEmpty(), dawn?.coerceAtLeast(need), shortfall, meterImpact(shortfall), cost(shortfall), thenBlocks)
        return listOf(gridOn, through, then)
    }

    /**
     * Chooses among the feasible strategies: manual intent first, then battery protection (feasibility), then the meter budget
     * (avoid crossing the allowance), then least grid energy, then verified cost. GRID_ON is always available as the safe default.
     */
    fun plan(c: PlanningContext): IntelligencePlan {
        val (need, reasons) = requiredReserve(c)
        val outcomes = compare(c)
        val feasible = outcomes.filter { it.feasible }
        val remaining = c.activeMeter?.let { c.meterRemaining.getOrNull(it) }
        val chosen: Strategy; val why: String
        when (c.intent) {
            Intent.KEEP_ON -> { chosen = Strategy.GRID_ON; why = "Your Keep ON instruction stands." }
            Intent.KEEP_OFF -> {
                val ok = feasible.firstOrNull { it.strategy != Strategy.GRID_ON }
                chosen = ok?.strategy ?: Strategy.GRID_ON
                why = if (ok != null) "Your Keep OFF instruction, within battery protection." else "Keep OFF is not safe now: " +
                    (outcomes.first { it.strategy == Strategy.SOLAR_BATTERY_THROUGH_NIGHT }.blockedBy.joinToString(", ") { Reasons.explain(it) })
            }
            Intent.AUTO -> {
                val battery = feasible.filter { it.strategy != Strategy.GRID_ON }
                // LAI-FINAL-01: a validated grid-budget principle treats the allowance as tight earlier (keeps some in hand).
                val headroom = c.adjust.budgetHeadroomPct.takeIf { it.isFinite() }?.coerceIn(0.0, 30.0) ?: 0.0
                val budgetTight = remaining != null && (c.plannedNightHighKwh ?: 0.0) * 100 >= remaining * (1 - headroom / 100.0)
                // LAI-FINAL-01: a validated economic principle lets verified cost decide between safe options whose grid energy
                // differs by no more than the tolerance. It never makes an unsafe option eligible.
                val tolerance = c.adjust.costToleranceKwh.takeIf { it.isFinite() }?.coerceIn(0.0, 1.0) ?: 0.0
                val best = when {
                    battery.isEmpty() -> null
                    budgetTight -> battery.minByOrNull { it.gridKwhHigh ?: Double.MAX_VALUE }
                    tolerance > 0 && battery.all { it.costPaisa != null } -> {
                        val least = battery.minOf { it.gridKwhHigh ?: Double.MAX_VALUE }
                        battery.filter { (it.gridKwhHigh ?: Double.MAX_VALUE) <= least + tolerance }.minByOrNull { it.costPaisa!! }
                    }
                    else -> battery.sortedWith(compareBy<StrategyOutcome>({ it.gridKwhHigh ?: Double.MAX_VALUE }, { it.costPaisa ?: Long.MAX_VALUE })).first()
                }
                chosen = best?.strategy ?: Strategy.GRID_ON
                why = when {
                    best == null -> "Battery protection keeps the grid on: " + outcomes.filter { it.strategy != Strategy.GRID_ON }.flatMap { it.blockedBy }.distinct().joinToString(", ") { Reasons.explain(it) }
                    budgetTight -> "The meter allowance is tight, so the plan uses the least grid energy the battery safely allows."
                    best.costPaisa != null -> "The battery can safely cover more of the night; it uses the least grid energy and cost."
                    else -> "The battery can safely cover more of the night; it uses the least grid energy (cost not verified, not used)."
                }
            }
        }
        return IntelligencePlan(need, reasons, outcomes, chosen, why, c.recovery)
    }
}

/**
 * FINAL-01: prospective scoring. At dusk the plan's prediction is kept; at dawn the actual outcome is compared, so every plan
 * leaves decision-outcome evidence. Pure.
 */
data class PlanPrediction(val nightStartMs: Long, val strategy: Strategy, val dawnLowPct: Double?, val nightHighKwh: Double?)
data class PlanScore(val prediction: PlanPrediction, val actualDawnPct: Double?, val actualNightKwh: Double?, val conservative: Boolean?, val demandWithinBand: Boolean?)

object PlanScoring {
    fun score(p: PlanPrediction, actualDawnPct: Double?, actualNightKwh: Double?): PlanScore = PlanScore(p, actualDawnPct, actualNightKwh,
        conservative = if (p.dawnLowPct == null || actualDawnPct == null) null else actualDawnPct >= p.dawnLowPct - 2.0,
        demandWithinBand = if (p.nightHighKwh == null || actualNightKwh == null) null else actualNightKwh <= p.nightHighKwh * 1.05)
}

/**
 * Item 5: the production decision path in one pure function, used by [pk.nisar.solarmaster.service.SimController]. The plan sets the
 * reserve requirement always and the strategy only inside its planning window and only in Auto; the engine then decides, and the
 * command interlocks — computed from independent evidence — have the last word.
 */
object DecisionPipeline {
    /** From one hour before the night begins until it ends. */
    fun inWindow(nowMs: Long, fromMinute: Long?, toMinute: Long?): Boolean {
        if (fromMinute == null || toMinute == null) return false
        val m = nowMs / 60_000L
        return m in (fromMinute - 60)..toMinute
    }
    fun snapshot(base: Snapshot, plan: IntelligencePlan, intent: Intent, window: Boolean): Snapshot =
        base.copy(reserveRequiredPct = plan.requiredReservePct, plannedStrategy = if (intent == Intent.AUTO && window) plan.chosen else null)
    fun decide(snap: Snapshot, intent: Intent, policy: Policy, evidence: InterlockEvidence): Decision =
        CommandInterlocks.apply(EnergyDecisionEngine.evaluate(snap, intent, policy), evidence, policy)
}
