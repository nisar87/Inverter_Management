package pk.nisar.solarmaster

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*

/** Item 6: observations check predictions; they never confirm a simulated strategy, and bindings must match. */
class PlanOutcomeTest {
    private val b = PlanBinding("inst-abc", "e".repeat(32), "controller@4")
    private fun plan(s: Strategy) = PlanRecord(100, 760, s, 40.0, 3.0, b, DecisionStatus.SIMULATED, 1L)
    private fun night(closed: Boolean?) = (100L until 760L).map { it to closed }

    @Test fun aSimulatedPlanIsNeverReportedAsExecuted() {
        val o = PlanOutcomes.evaluate(plan(Strategy.SOLAR_BATTERY_THROUGH_NIGHT), b, GridDuringNight.OPEN_ALL, 2.8, 45.0)!!
        assertFalse(o.strategyExecuted); assertTrue(o.note.startsWith("Simulation"))
        assertEquals(false, PlanOutcomes.encode(o).getBoolean("strategyExecuted"))
    }

    @Test fun theReserveIsCheckedOnlyWhenTheGridReallyWasAsThePlanAssumed() {
        val mismatch = PlanOutcomes.evaluate(plan(Strategy.SOLAR_BATTERY_THROUGH_NIGHT), b, GridDuringNight.CLOSED_ALL, 2.8, 90.0)!!
        assertFalse(mismatch.reserveComparable); assertNull(mismatch.reserveConservative); assertEquals(true, mismatch.demandWithinBand)
        val match = PlanOutcomes.evaluate(plan(Strategy.GRID_ON), b, GridDuringNight.CLOSED_ALL, 4.0, 30.0)!!
        assertTrue(match.reserveComparable); assertEquals(false, match.reserveConservative); assertEquals(false, match.demandWithinBand)
        assertFalse(PlanOutcomes.evaluate(plan(Strategy.SOLAR_BATTERY_THEN_GRID), b, GridDuringNight.MIXED, 2.0, 50.0)!!.reserveComparable)
    }

    @Test fun aRecordForAnotherInstallationInverterOrAuthorityIsDiscarded() {
        val p = plan(Strategy.GRID_ON)
        assertNull(PlanOutcomes.evaluate(p, b.copy(installation = "inst-other"), GridDuringNight.CLOSED_ALL, 2.0, 50.0))
        assertNull(PlanOutcomes.evaluate(p, b.copy(equipment = "f".repeat(32)), GridDuringNight.CLOSED_ALL, 2.0, 50.0))
        assertNull(PlanOutcomes.evaluate(p, b.copy(authority = "controller@5"), GridDuringNight.CLOSED_ALL, 2.0, 50.0))
    }

    @Test fun theGridStateComesFromEnoughReadings() {
        assertEquals(GridDuringNight.OPEN_ALL, PlanOutcomes.gridDuring(night(false), 100, 760))
        assertEquals(GridDuringNight.CLOSED_ALL, PlanOutcomes.gridDuring(night(true), 100, 760))
        assertEquals(GridDuringNight.MIXED, PlanOutcomes.gridDuring(night(true).take(300) + night(false).drop(300), 100, 760))
        assertEquals(GridDuringNight.UNKNOWN, PlanOutcomes.gridDuring(night(true).take(100), 100, 760))
        assertEquals(GridDuringNight.UNKNOWN, PlanOutcomes.gridDuring(night(null), 100, 760))
    }

    @Test fun recordsRoundTrip() {
        val p = plan(Strategy.SOLAR_BATTERY_THEN_GRID)
        assertEquals(p, PlanOutcomes.decode(JSONObject(PlanOutcomes.encode(p).toString())))
    }
}
