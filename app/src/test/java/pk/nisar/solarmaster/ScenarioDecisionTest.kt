package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*

/**
 * Scripted situations through the real decision engine. Each states what the house looks like and what the app may decide, and
 * checks the one rule that matters most: nothing electrical is ever actuated unless the owner has commissioned automatic control.
 */
class ScenarioDecisionTest {
    private fun snap(
        closed: Boolean? = true, solar: Double? = 2000.0, load: Double? = 800.0, reserve: Double? = 80.0, external: Double? = 20.0,
        inverterAge: Long? = 30, breakerAge: Long? = 30, pump: PumpEvidence = PumpEvidence.CLEAR, cause: OpenCause = OpenCause.CONTROLLER_CONFIRMED,
        mode: Commissioning = Commissioning.AUTO_ENABLED, fault: Boolean = false, prepaidLow: Boolean = false
    ) = Snapshot(
        inverterAgeSec = inverterAge, tuyaAgeSec = breakerAge, breakerClosed = closed, solarW = solar, loadW = load, reservePct = reserve,
        externalLoadW = external, remainingHundredths = 9_000, baselineKnown = true, faultOrTrip = fault, prepaidLow = prepaidLow,
        solarSustainedMin = 60, minutesSinceSwitch = 120, transitionsLastHour = 0, commissioning = mode, reserveLowPct = reserve,
        pumpEvidence = pump, openCause = cause)

    @Test fun staleInverterDataHoldsAndNeverActs() {
        val d = EnergyDecisionEngine.evaluate(snap(inverterAge = 400), Intent.AUTO)
        assertEquals(Action.HOLD, d.action); assertEquals(listOf("DATA_STALE"), d.reasons); assertFalse(d.actuate)
    }

    @Test fun aBlockedOrUnreachableVendorMeansNoReadingAndNoAction() {
        val d = EnergyDecisionEngine.evaluate(snap(inverterAge = null, solar = null, load = null), Intent.AUTO)
        assertEquals(Action.HOLD, d.action); assertEquals(listOf("DATA_STALE"), d.reasons); assertFalse(d.actuate)
    }

    @Test fun anUnknownBreakerPositionHoldsEvenWithPerfectSolar() {
        val d = EnergyDecisionEngine.evaluate(snap(breakerAge = null, closed = null), Intent.AUTO)
        assertEquals(Action.HOLD, d.action); assertEquals(listOf("BREAKER_STATE_UNKNOWN"), d.reasons); assertFalse(d.actuate)
    }

    @Test fun gridOffAndBatteryLowAsksForTheGridBack() {
        val d = EnergyDecisionEngine.evaluate(snap(closed = false, solar = 0.0, load = 800.0, reserve = 30.0), Intent.AUTO)
        assertEquals(Action.REQUEST_ON, d.action); assertEquals("RESERVE_NEEDED", d.reasons.first()); assertTrue(d.actuate)
    }

    @Test fun theSameSituationNeverActuatesBeforeAutomaticControlIsCommissioned() {
        for (m in listOf(Commissioning.MANUAL_ONLY, Commissioning.SIMULATION)) {
            val d = EnergyDecisionEngine.evaluate(snap(closed = false, solar = 0.0, load = 800.0, reserve = 30.0, mode = m), Intent.AUTO)
            assertEquals(Action.REQUEST_ON, d.action); assertFalse("$m must not actuate", d.actuate)
        }
    }

    @Test fun anOpenBreakerWithoutAKnownCauseIsReportedNeverClosed() {
        val d = EnergyDecisionEngine.evaluate(snap(closed = false, solar = 0.0, reserve = 30.0, cause = OpenCause.UNKNOWN), Intent.AUTO)
        assertEquals(Action.ALERT_ONLY, d.action); assertFalse(d.actuate)
    }

    @Test fun aHeavyGridOnlyLoadKeepsTheGridConnectedEvenWithSurplusSun() {
        val d = EnergyDecisionEngine.evaluate(snap(external = 2_000.0), Intent.AUTO)
        assertEquals(Action.HOLD, d.action); assertEquals(listOf("HEAVY_LOAD_ACTIVE"), d.reasons)
    }

    @Test fun aLowBatteryNeverMovesTheHouseOffTheGrid() {
        val d = EnergyDecisionEngine.evaluate(snap(reserve = 30.0), Intent.AUTO)
        assertEquals(Action.HOLD, d.action); assertEquals(listOf("RESERVE_LOW"), d.reasons)
    }

    @Test fun aTripOrLowPrepaidBalanceOnlyAlerts() {
        assertEquals(Action.ALERT_ONLY, EnergyDecisionEngine.evaluate(snap(fault = true, closed = false), Intent.AUTO).action)
        assertEquals(Action.ALERT_ONLY, EnergyDecisionEngine.evaluate(snap(prepaidLow = true), Intent.AUTO).action)
    }

    @Test fun sweepNothingActuatesUnlessCommissionedAndAutomaticNeverActsOnStaleData() {
        val ages = listOf(null, 0L, 30L, 181L, 5_000L)
        for (mode in Commissioning.values()) for (intent in Intent.values()) for (closed in listOf(true, false, null))
            for (age in ages) for (reserve in listOf(null, 10.0, 50.0, 95.0)) for (solar in listOf(0.0, 300.0, 3000.0)) {
                val d = EnergyDecisionEngine.evaluate(snap(closed = closed, solar = solar, reserve = reserve, inverterAge = age, mode = mode), intent)
                if (mode != Commissioning.AUTO_ENABLED) assertFalse("$mode/$intent/$closed/$age/$reserve/$solar", d.actuate)
                if (intent == Intent.AUTO && (age == null || age > 180)) {
                    assertFalse("stale data must never actuate: $mode/$closed/$age", d.actuate); assertTrue(d.action == Action.HOLD || d.action == Action.ALERT_ONLY)
                }
            }
    }
}
