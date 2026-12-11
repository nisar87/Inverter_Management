package pk.nisar.solarmaster.core

import java.time.LocalDate

/**
 * Item 1: historical replay through [IntelligenceEngine]. For each night it rebuilds the planning context from evidence that was
 * available at dusk of that night ONLY — demand and harvest bands from earlier complete days, the reserve at dusk — plans, and then
 * checks the plan against what the following night and day actually measured. Nothing measured after the dusk of a night can enter
 * that night's plan (see [contextFor]); tests assert this by changing the future and comparing plans.
 *
 * It is an assessment of the planner on saved data, not a record of anything done: no strategy was carried out.
 */
data class ReplayDay(
    val date: LocalDate,
    /** Measured load from dusk of [date] to dawn of the next day, kWh; null unless the night is at least 90 % covered. */
    val nightKwh: Double?,
    /** Measured solar harvest of [date], kWh; null unless the day is complete. */
    val harvestKwh: Double?,
    /** Battery level at dusk of [date] from the inverter's own reading, %; null when not available. */
    val duskReservePct: Double?,
)

data class ReplayNight(val date: LocalDate, val plan: IntelligencePlan, val actualNightKwh: Double?, val simulatedDawnPct: Double?,
                       val demandWithinBand: Boolean?, val unsafe: Boolean, val tooCautious: Boolean)

data class PlanReplayReport(val nights: List<ReplayNight>, val skipped: Int) {
    val evaluated get() = nights.size
    val byStrategy get() = nights.groupingBy { it.plan.chosen }.eachCount()
    val unsafeNights get() = nights.count { it.unsafe }
    val demandCovered get() = nights.count { it.demandWithinBand == true }
    val demandChecked get() = nights.count { it.demandWithinBand != null }
    val cautiousNights get() = nights.count { it.tooCautious }
}

object PlanReplay {
    const val MIN_HISTORY_NIGHTS = NightDemand.MIN_NIGHTS
    const val WINDOW_DAYS = 28
    /** The reported battery level carries this much assumed uncertainty in replay. */
    const val REPORTED_UNCERTAINTY_PCT = 10.0

    private fun percentile(v: List<Double>, q: Double): Double { val s = v.sorted(); return s[((s.size - 1) * q).toInt().coerceIn(0, s.size - 1)] }

    /**
     * The context for the night that starts at dusk of [days][index]. Uses only entries strictly before [index] for demand and
     * harvest (the harvest of the night's own day is known by dusk, but tomorrow's is not), and the dusk reserve of [index] itself.
     */
    fun contextFor(days: List<ReplayDay>, index: Int, bankWh: Double, policy: Policy, nightHours: Double = 12.0, demandCorrection: Double = 1.0): PlanningContext? {
        val d = days[index]
        val past = days.subList(0, index).takeLast(WINDOW_DAYS)
        val nights = past.mapNotNull { it.nightKwh }
        val harvests = (past + d).mapNotNull { it.harvestKwh }.takeLast(WINDOW_DAYS)
        val reserve = d.duskReservePct ?: return null
        val qualified = nights.size >= MIN_HISTORY_NIGHTS
        return PlanningContext(0L,
            if (qualified) percentile(nights, 0.2) else null, if (qualified) percentile(nights, 0.5) else null, if (qualified) percentile(nights, 0.9) else null, nightHours,
            harvests.takeIf { it.size >= MIN_HISTORY_NIGHTS }?.let { percentile(it, 0.2) }, harvests.takeIf { it.size >= MIN_HISTORY_NIGHTS }?.let { percentile(it, 0.5) },
            0.0, (reserve - REPORTED_UNCERTAINTY_PCT).coerceAtLeast(0.0), REPORTED_UNCERTAINTY_PCT, bankWh,
            listOf(null, null), null, null, PumpEvidence.CLEAR, null, Intent.AUTO, null, policy, demandCorrection)
    }

    /** A night counts as "recovering" when the battery was not back above this level by dusk (LAI-FINAL-01 recovery principle). */
    const val RECOVERING_BELOW_PCT = 55.0

    fun run(days: List<ReplayDay>, bankWh: Double, policy: Policy = Policy(), demandCorrection: Double = 1.0, adjust: PlanAdjustments = PlanAdjustments()): PlanReplayReport {
        val sorted = days.sortedBy { it.date }.distinctBy { it.date }
        val out = ArrayList<ReplayNight>(); var skipped = 0
        for (i in sorted.indices) {
            val base = contextFor(sorted, i, bankWh, policy, demandCorrection = demandCorrection) ?: run { skipped++; null } ?: continue
            val recovering = (sorted[i].duskReservePct ?: 100.0) < RECOVERING_BELOW_PCT
            val ctx = base.copy(adjust = adjust, recovery = if (recovering) RecoveryAdvice(true, null, "REPLAY_LOW_AT_DUSK", null) else null)
            val plan = IntelligenceEngine.plan(ctx)
            val actual = sorted[i].nightKwh
            val dawn = actual?.let { ctx.reserveLowPct!! - it * 1000.0 / bankWh * 100.0 }
            val battery = plan.chosen == Strategy.SOLAR_BATTERY_THROUGH_NIGHT
            out += ReplayNight(sorted[i].date, plan, actual, dawn,
                demandWithinBand = if (actual == null || ctx.nightHighKwh == null) null else actual <= ctx.nightHighKwh * 1.05,
                // A battery night that would really have gone below the protected floor is unsafe; this is the number that must stay at zero.
                unsafe = battery && dawn != null && dawn < policy.runwayFloorPct,
                // A grid night on which the battery would in fact have stayed well above the requirement.
                tooCautious = plan.chosen == Strategy.GRID_ON && dawn != null && dawn >= plan.requiredReservePct + 10)
        }
        return PlanReplayReport(out, skipped)
    }
}
