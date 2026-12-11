package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*

/**
 * Item 5: the production decision path (plan → snapshot → engine → interlocks) as SimController runs it. The chosen strategy changes
 * the simulated decision; independent interlocks still have the last word; manual intent and the window bound its influence.
 */
class DecisionPipelineTest {
    private val now = 29_000_000L * 60_000L                 // an epoch minute, as a timestamp
    private val nightFrom = 29_000_030L; private val nightTo = nightFrom + 660
    private fun ctx(reserve: Double = 85.0, pump: PumpEvidence = PumpEvidence.CLEAR, intent: Intent = Intent.AUTO) = PlanningContext(now, 1.8, 2.4, 3.0, 11.0, 8.0, 10.0, 0.0,
        reserve, 8.0, 9600.0, listOf(9_000L, 5_000L), 0, null, pump, 600.0, intent, null)
    private fun base(closed: Boolean, solar: Double, load: Double, reserve: Double = 85.0, pump: PumpEvidence = PumpEvidence.CLEAR, discharge: Double? = null) = Snapshot(
        inverterAgeSec = 30, tuyaAgeSec = 30, breakerClosed = closed, solarW = solar, loadW = load, reservePct = reserve + 4, externalLoadW = 20.0,
        remainingHundredths = 9_000, baselineKnown = true, faultOrTrip = false, prepaidLow = false, solarSustainedMin = 60, minutesSinceSwitch = 120,
        transitionsLastHour = 0, commissioning = Commissioning.SIMULATION, deficitSustainedMin = if (discharge != null) 20 else 0, batteryDischargeW = discharge,
        shortfall = if (discharge != null) Shortfall.INSUFFICIENT_SOLAR else Shortfall.UNKNOWN, reserveLowPct = reserve, reserveUncertaintyPct = 8.0, pumpEvidence = pump,
        openCause = OpenCause.CONTROLLER_CONFIRMED)
    private fun evidence(closed: Boolean, reserve: Double = 85.0, required: Double, runway: Int? = 600, pump: PumpEvidence = PumpEvidence.CLEAR) = InterlockEvidence(
        true, true, closed, 30, 0L, false, null, OpenCause.CONTROLLER_CONFIRMED, 20.0, pump, false, 9_000, true, 120, 0, true,
        reserveLowPct = reserve, reserveRequiredPct = required, runwayMin = runway)
    private fun run(closed: Boolean, solar: Double, load: Double, reserve: Double = 85.0, intent: Intent = Intent.AUTO, at: Long = now,
                    pump: PumpEvidence = PumpEvidence.CLEAR, runway: Int? = 600, discharge: Double? = null): Decision {
        val plan = IntelligenceEngine.plan(ctx(reserve, pump, intent))
        val snap = DecisionPipeline.snapshot(base(closed, solar, load, reserve, pump, discharge), plan, intent, DecisionPipeline.inWindow(at, nightFrom, nightTo))
        return DecisionPipeline.decide(snap, intent, Policy(), evidence(closed, reserve, plan.requiredReservePct, runway, pump))
    }

    @Test fun aBatteryPlanMovesTheEveningOntoTheBatteryInSimulationOnly() {
        val d = run(closed = true, solar = 50.0, load = 600.0)
        assertEquals(Action.REQUEST_OFF, d.action); assertTrue(d.reasons.single().startsWith("PLAN_SOLAR_BATTERY")); assertFalse("simulation never actuates", d.actuate)
    }

    @Test fun outsideTheWindowTheSameEveningKeepsTheGrid() {
        assertEquals(listOf("SOLAR_NOT_SUFFICIENT"), run(closed = true, solar = 50.0, load = 600.0, at = now - 6 * 3_600_000L).reasons)
    }

    @Test fun independentInterlocksStillHaveTheLastWord() {
        val short = run(closed = true, solar = 50.0, load = 600.0, runway = 30)
        assertEquals(Action.HOLD, short.action); assertTrue("IL_RUNWAY_SHORT" in short.reasons)
        val pump = run(closed = true, solar = 50.0, load = 600.0, pump = PumpEvidence.PUMP_ACTIVE)
        assertNotEquals(Action.REQUEST_OFF, pump.action)
    }

    @Test fun aLowReservePlanKeepsTheGridOnAndSaysSo() {
        val d = run(closed = true, solar = 50.0, load = 600.0, reserve = 40.0)
        assertEquals(Action.HOLD, d.action); assertEquals(listOf("PLAN_GRID_ON"), d.reasons)
    }

    @Test fun manualIntentIsNeverOverriddenByThePlan() {
        assertEquals(listOf("MANUAL_ON"), run(closed = true, solar = 50.0, load = 600.0, intent = Intent.KEEP_ON).reasons)
    }

    @Test fun withTheGridOffABatteryPlanCarriesTheNightInsteadOfReconnectingOnTheFirstDrawdown() {
        val planned = run(closed = false, solar = 0.0, load = 600.0, discharge = 600.0)
        assertEquals(Action.HOLD, planned.action); assertTrue(planned.reasons.single().startsWith("PLAN_SOLAR_BATTERY"))
        val unplanned = run(closed = false, solar = 0.0, load = 600.0, discharge = 600.0, at = now - 6 * 3_600_000L)
        // Without the plan the engine asks for the grid; closing is then stopped by the uncommissioned motor-restart interlock.
        assertTrue(unplanned.reasons.toString(), "LOW_SOLAR" in unplanned.reasons && "IL_MOTOR_RESTART_UNVERIFIED" in unplanned.reasons)
    }
}
