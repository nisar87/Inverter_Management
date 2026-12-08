package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*

class EnergyDecisionEngineTest {
    private fun snap(closed: Boolean? = true, solar: Double? = 850.0, load: Double? = 650.0, reserve: Double? = 80.0, ext: Double? = 0.0,
                     remaining: Long? = 10_000, baseline: Boolean = true, fault: Boolean = false, sustained: Int = 15, sinceSwitch: Int? = 60,
                     perHour: Int = 0, inv: Long? = 30, tuya: Long? = 30, mode: Commissioning = Commissioning.AUTO_ENABLED, prepaidLow: Boolean = false, deficit: Int = 15) =
        Snapshot(inv, tuya, closed, solar, load, reserve, ext, remaining, baseline, fault, prepaidLow, sustained, sinceSwitch, perHour, mode, deficit)

    private fun run(s: Snapshot, i: Intent = Intent.AUTO) = EnergyDecisionEngine.evaluate(s, i)

    @Test fun stableSurplusAllowsOff() = assertEquals(Action.REQUEST_OFF, run(snap()).action)

    @Test fun fiveHundredSolarWithThousandLoadIsNotSufficient() =
        assertEquals("SOLAR_NOT_SUFFICIENT", run(snap(solar = 500.0, load = 1000.0)).reasons.first())

    @Test fun lowSolarWithGridOffRequestsOn() = assertEquals(Action.REQUEST_ON, run(snap(closed = false, solar = 350.0)).action)

    @Test fun bandBetweenThresholdsHolds() = assertEquals(Action.HOLD, run(snap(closed = false, solar = 450.0)).action)

    @Test fun keepOnSurvivesStrongSunAndPumpStopping() {
        assertEquals(Action.HOLD, run(snap(closed = true, solar = 3000.0, load = 300.0, ext = 0.0), Intent.KEEP_ON).action)
    }

    @Test fun keepOnIsNotOverriddenByMeterLockWithoutAlert() {
        val d = run(snap(closed = false, remaining = 0), Intent.KEEP_ON)
        assertEquals(Action.ALERT_ONLY, d.action); assertTrue("METER_LOCKED" in d.reasons)
    }

    @Test fun keepOffNeverSwitchesOnForLowReserve() {
        assertEquals(Action.HOLD, run(snap(closed = false, solar = 0.0, reserve = 10.0), Intent.KEEP_OFF).action)
    }

    @Test fun likelyPumpVetoesAutomaticOff() {
        assertEquals("HEAVY_LOAD_ACTIVE", run(snap(ext = 2700.0)).reasons.first())
        assertEquals("EXTERNAL_LOAD_UNKNOWN", run(snap(ext = null)).reasons.first())
    }

    @Test fun keepOffWithPumpRunningAlertsInsteadOfCutting() {
        val d = run(snap(ext = 2700.0), Intent.KEEP_OFF)
        assertEquals(Action.ALERT_ONLY, d.action); assertFalse(d.actuate)
    }

    @Test fun exhaustedMeterBlocksRoutineReconnect() = assertEquals(Action.ALERT_ONLY, run(snap(closed = false, solar = 100.0, remaining = 0)).action)

    @Test fun unknownBaselineBlocksReconnect() = assertEquals(Action.ALERT_ONLY, run(snap(closed = false, solar = 100.0, baseline = false)).action)

    @Test fun staleOrMissingDataHolds() {
        assertEquals("DATA_STALE", run(snap(inv = 900)).reasons.first())
        assertEquals("DATA_STALE", run(snap(solar = null)).reasons.first())
        assertEquals("BREAKER_STATE_UNKNOWN", run(snap(tuya = 900)).reasons.first())
        assertEquals("BREAKER_STATE_UNKNOWN", run(snap(closed = null)).reasons.first())
    }

    @Test fun invalidNumericsAndFutureTimestampsDoNotPermitSwitching() {
        assertEquals(Action.HOLD, run(snap(inv = -1)).action)
        assertEquals(Action.HOLD, run(snap(tuya = -1)).action)
        assertEquals(Action.HOLD, run(snap(reserve = Double.NaN)).action)
        assertEquals(Action.HOLD, run(snap(solar = Double.POSITIVE_INFINITY)).action)
        assertEquals(Action.HOLD, run(snap(ext = Double.NaN)).action)
    }

    @Test fun tripOrFaultNeverRecloses() {
        for (i in Intent.values()) assertEquals(Action.ALERT_ONLY, run(snap(closed = false, fault = true), i).action)
    }

    @Test fun dwellAndTransitionCapsStopChatter() {
        assertEquals("DWELL", run(snap(sinceSwitch = 3)).reasons.first())
        assertEquals("TRANSITION_LIMIT", run(snap(perHour = 2)).reasons.first())
        assertEquals("WAITING_FOR_STABLE_SUN", run(snap(sustained = 4)).reasons.first())
    }

    @Test fun onlyAutoEnabledMayActuate() {
        assertTrue(run(snap()).actuate)
        assertFalse(run(snap(mode = Commissioning.SIMULATION)).actuate)
        assertFalse(run(snap(mode = Commissioning.MANUAL_ONLY)).actuate)
    }

    @Test fun lowReserveBlocksOffAndBringsGridBack() {
        assertEquals("RESERVE_LOW", run(snap(reserve = 30.0)).reasons.first())
        assertEquals("RESERVE_NEEDED", run(snap(closed = false, reserve = 30.0, solar = 900.0)).reasons.first())
    }

    @Test fun passingCloudDoesNotBringTheGridBack() {
        val d = run(snap(closed = false, solar = 350.0, load = 900.0, deficit = 2))
        assertEquals(Action.HOLD, d.action); assertEquals("WAITING_FOR_SUSTAINED_DEFICIT", d.reasons.first())
        assertEquals(Action.REQUEST_ON, run(snap(closed = false, solar = 350.0, load = 900.0, deficit = 5)).action)
    }

    @Test fun lowSolarFromFullBatteryAndLowDemandIsNotADeficit() {
        val d = run(snap(closed = false, solar = 100.0, load = 160.0, reserve = 100.0, deficit = 30))
        assertEquals(Action.HOLD, d.action); assertEquals("LOW_SOLAR_NO_DEFICIT", d.reasons.first())
    }

    @Test fun lowReserveIsNotDelayedByTheCloudWait() {
        val d = run(snap(closed = false, solar = 350.0, load = 900.0, reserve = 30.0, deficit = 0))
        assertEquals(Action.REQUEST_ON, d.action); assertEquals("RESERVE_NEEDED", d.reasons.first())
    }

    @Test fun lockedMeterAlertsBeforeAnyWait() {
        assertEquals(Action.ALERT_ONLY, run(snap(closed = false, solar = 350.0, load = 900.0, remaining = 0, deficit = 0)).action)
    }
}
