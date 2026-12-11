package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import java.time.LocalDate

/** Item 1: replay through the unified planner uses only evidence available at each dusk. */
class PlanReplayTest {
    private val start = LocalDate.of(2026, 9, 1)
    private fun days(n: Int, night: (Int) -> Double? = { 2.5 + (it % 5) * 0.2 }, harvest: (Int) -> Double? = { 12.0 }, dusk: (Int) -> Double? = { 85.0 }) =
        (0 until n).map { ReplayDay(start.plusDays(it.toLong()), night(it), harvest(it), dusk(it)) }

    @Test fun nothingAfterDuskEntersThatNightsPlan() {
        val base = days(40)
        val changedFuture = base.mapIndexed { i, d -> when { i > 20 -> d.copy(nightKwh = 9.0, harvestKwh = 0.5, duskReservePct = 30.0); i == 20 -> d.copy(nightKwh = 9.0); else -> d } }
        // Night 20's own measured night and every later day may change; its plan must not (its own day's harvest is known by dusk).
        assertEquals(PlanReplay.contextFor(base, 20, 9600.0, Policy()), PlanReplay.contextFor(changedFuture, 20, 9600.0, Policy()))
        assertEquals(IntelligenceEngine.plan(PlanReplay.contextFor(base, 20, 9600.0, Policy())!!), IntelligenceEngine.plan(PlanReplay.contextFor(changedFuture, 20, 9600.0, Policy())!!))
        // but an earlier change does reach it
        val changedPast = base.mapIndexed { i, d -> if (i in 5..19) d.copy(nightKwh = 7.0) else d }
        assertNotEquals(PlanReplay.contextFor(base, 20, 9600.0, Policy())!!.nightHighKwh, PlanReplay.contextFor(changedPast, 20, 9600.0, Policy())!!.nightHighKwh)
    }

    @Test fun earlyNightsAreUnqualifiedAndKeepTheGridAndNightsWithoutAReserveAreSkipped() {
        val r = PlanReplay.run(days(30, dusk = { if (it == 25) null else 85.0 }), 9600.0)
        assertEquals(1, r.skipped); assertEquals(29, r.evaluated)
        assertTrue(r.nights.take(7).all { it.plan.chosen == Strategy.GRID_ON && "NIGHT_DEMAND_UNQUALIFIED" in it.plan.reserveReasons })
        assertTrue(r.nights.drop(8).any { it.plan.chosen != Strategy.GRID_ON })
    }

    @Test fun aSuddenlyHeavyNightIsCountedAsUnsafeIfTheBatteryWasPlanned() {
        val r = PlanReplay.run(days(30, night = { if (it == 29) 8.0 else 2.5 }), 9600.0)
        val last = r.nights.last()
        assertEquals(Strategy.SOLAR_BATTERY_THROUGH_NIGHT, last.plan.chosen)
        assertTrue(last.unsafe); assertEquals(false, last.demandWithinBand); assertEquals(1, r.unsafeNights)
    }
}
