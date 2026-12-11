package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*

class EnergyDecisionEngineTest {
    private fun snap(closed: Boolean? = true, solar: Double? = 850.0, load: Double? = 650.0, reserve: Double? = 80.0, ext: Double? = 0.0,
                     remaining: Long? = 10_000, baseline: Boolean = true, fault: Boolean = false, sustained: Int = 15, sinceSwitch: Int? = 60,
                     perHour: Int = 0, inv: Long? = 30, tuya: Long? = 30, mode: Commissioning = Commissioning.AUTO_ENABLED, prepaidLow: Boolean = false, deficit: Int = 15,
                     discharge: Double? = null, shortfall: Shortfall = Shortfall.UNKNOWN, low: Double? = null, unc: Double? = null,
                     required: Double? = null, pump: PumpEvidence = PumpEvidence.CLEAR, cause: OpenCause = OpenCause.CONTROLLER_CONFIRMED) =
        Snapshot(inv, tuya, closed, solar, load, reserve, ext, remaining, baseline, fault, prepaidLow, sustained, sinceSwitch, perHour, mode, deficit,
            discharge, shortfall, low, unc, required, pump, cause)

    @Test fun lowPvVoltageMeansTheSunIsNotRealSoTheGridStaysOn() {
        assertEquals(Action.REQUEST_OFF, run(snap().copy(pvVolt = 380.0)).action)
        val low = run(snap().copy(pvVolt = 60.0))
        assertEquals(Action.HOLD, low.action); assertFalse(low.actuate)
        assertEquals(Action.REQUEST_OFF, run(snap().copy(pvVolt = null)).action)  // unknown voltage does not add a veto
    }

    private fun run(s: Snapshot, i: Intent = Intent.AUTO) = EnergyDecisionEngine.evaluate(s, i)

    // --- Why the breaker is open decides whether closing it is even a candidate (AUD-02, GAP-02) ---

    @Test fun anUnexplainedOpeningIsNeverReclosedByAutoOrKeepOn() {
        for (cause in listOf(OpenCause.EXTERNAL_UNEXPLAINED, OpenCause.TRIP_SUSPECTED, OpenCause.UNKNOWN)) {
            val auto = run(snap(closed = false, solar = 100.0, reserve = 10.0, cause = cause))
            assertEquals(Action.ALERT_ONLY, auto.action); assertEquals("OPEN_CAUSE_" + cause.name, auto.reasons.first())
            val keepOn = run(snap(closed = false, cause = cause), Intent.KEEP_ON)
            assertEquals(Action.ALERT_ONLY, keepOn.action); assertTrue("OPEN_CAUSE_" + cause.name in keepOn.reasons)
            assertFalse(auto.actuate || keepOn.actuate)
        }
    }

    @Test fun theDefaultOpenCauseIsUnknownSoAnUnclassifiedSnapshotCannotClose() {
        val s = Snapshot(30, 30, false, 100.0, 900.0, 10.0, 0.0, 10_000, true, false, false, 15, 60, 0, Commissioning.AUTO_ENABLED, 15)
        assertEquals(OpenCause.UNKNOWN, s.openCause)
        assertNotEquals(Action.REQUEST_ON, run(s).action); assertNotEquals(Action.REQUEST_ON, run(s, Intent.KEEP_ON).action)
    }

    @Test fun aControllerConfirmedOpeningIsOnlyNecessaryAndKeepsTheOtherChecks() {
        assertEquals(Action.REQUEST_ON, run(snap(closed = false, solar = 100.0, reserve = 10.0)).action)
        assertEquals(Action.ALERT_ONLY, run(snap(closed = false, solar = 100.0, reserve = 10.0, remaining = 0)).action)
        assertEquals(Action.ALERT_ONLY, run(snap(closed = false, solar = 100.0, reserve = 10.0, fault = true)).action)
        assertEquals(Action.HOLD, run(snap(closed = false, solar = 100.0, reserve = 10.0, sinceSwitch = 3)).action)
    }

    @Test fun aClosedBreakerIsUnaffectedByAStaleOpenCause() {
        assertEquals(Action.REQUEST_OFF, run(snap(cause = OpenCause.TRIP_SUSPECTED)).action)
    }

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

    // ---- Checkpoint 2: measured drawdown, reserve handling, pump evidence ----
    @Test fun measuredDischargeIsADeficitEvenWithStrongSolar() {
        val d = run(snap(closed = false, solar = 1800.0, load = 2500.0, reserve = 80.0, discharge = 700.0, deficit = 6, shortfall = Shortfall.EXCESSIVE_LOAD))
        assertEquals(Action.REQUEST_ON, d.action); assertEquals("EXCESSIVE_LOAD", d.reasons.first())
    }
    @Test fun drawdownWithoutClassificationIsStillNamed() {
        val d = run(snap(closed = false, solar = 1200.0, load = 1500.0, reserve = 80.0, discharge = 300.0, deficit = 6, shortfall = Shortfall.UNKNOWN))
        assertEquals("BATTERY_DRAWDOWN", d.reasons.first())
    }
    @Test fun briefDrawdownWaitsAndPassingCloudWaits() {
        assertEquals("WAITING_FOR_SUSTAINED_DEFICIT", run(snap(closed = false, solar = 1800.0, load = 2500.0, discharge = 700.0, deficit = 2)).reasons.first())
        assertEquals("WAITING_FOR_SUSTAINED_DEFICIT", run(snap(closed = false, solar = 300.0, load = 900.0, discharge = 600.0, deficit = 30, shortfall = Shortfall.PASSING_CLOUD)).reasons.first())
    }
    @Test fun noDischargeAtHighSolarHolds() = assertEquals("SOLAR_IN_BAND", run(snap(closed = false, solar = 1800.0, load = 900.0, discharge = 0.0)).reasons.first())
    @Test fun curtailedLowSolarDoesNotBringTheGridBack() =
        assertEquals("LOW_SOLAR_NO_DEFICIT", run(snap(closed = false, solar = 300.0, load = 350.0, discharge = 0.0, deficit = 0)).reasons.first())
    @Test fun unknownReserveNeverAllowsGridOff() {
        assertEquals("RESERVE_UNKNOWN", run(snap(reserve = null)).reasons.first())
        assertEquals("RESERVE_UNKNOWN", run(snap(reserve = Double.NaN)).reasons.first())
        assertEquals(Action.HOLD, run(snap(reserve = 150.0)).action)
    }
    @Test fun unknownReserveWithGridOffWaitsThenRequestsGridWhileDischarging() {
        assertEquals("RESERVE_UNKNOWN", run(snap(closed = false, solar = 900.0, load = 700.0, reserve = null)).reasons.first())
        assertEquals("RESERVE_UNKNOWN_WAITING", run(snap(closed = false, solar = 900.0, load = 1500.0, reserve = null, discharge = 600.0, deficit = 2)).reasons.first())
        val d = run(snap(closed = false, solar = 900.0, load = 1500.0, reserve = null, discharge = 600.0, deficit = 8))
        assertEquals(Action.REQUEST_ON, d.action); assertEquals("RESERVE_UNKNOWN_DISCHARGING", d.reasons.first())
    }
    @Test fun uncertainReserveBlocksOffAndUsesLowerBoundForOn() {
        assertEquals("RESERVE_UNCERTAIN", run(snap(reserve = 90.0, unc = 40.0)).reasons.first())
        assertEquals("RESERVE_UNCERTAIN", run(snap(reserve = 90.0, unc = Double.NaN)).reasons.first())
        // Estimate looks fine but its lower bound is under the requirement: the grid is requested, not refused.
        assertEquals("RESERVE_NEEDED", run(snap(closed = false, solar = 900.0, reserve = 70.0, low = 40.0)).reasons.first())
        assertEquals("RESERVE_LOW", run(snap(reserve = 70.0, low = 40.0)).reasons.first())
    }
    @Test fun lowerBoundAboveEstimateIsIgnored() = assertEquals("RESERVE_LOW", run(snap(reserve = 30.0, low = 95.0)).reasons.first())
    @Test fun dynamicRequirementRaisesButNeverLowersTheLevel() {
        assertEquals("RESERVE_LOW", run(snap(reserve = 60.0, required = 75.0)).reasons.first())
        assertEquals(Action.REQUEST_OFF, run(snap(reserve = 60.0, required = 20.0)).action)
        assertEquals("RESERVE_NEEDED", run(snap(closed = false, solar = 900.0, reserve = 60.0, required = 75.0)).reasons.first())
    }
    @Test fun gridOffNeedsPositivePumpEvidence() {
        for (e in PumpEvidence.values().filter { it != PumpEvidence.CLEAR }) {
            val d = run(snap(pump = e)); assertEquals("PUMP_EVIDENCE_${e.name}", d.reasons.first()); assertEquals(Action.HOLD, d.action)
        }
        assertEquals(Action.REQUEST_OFF, run(snap(pump = PumpEvidence.CLEAR)).action)
    }
    @Test fun everyPumpReasonHasPlainWords() {
        for (r in listOf("PUMP_EVIDENCE_UNKNOWN","PUMP_EVIDENCE_NOT_CONFIRMED","PUMP_EVIDENCE_STALE","PUMP_EVIDENCE_PUMP_ACTIVE","PUMP_EVIDENCE_PUMP_RECENT",
            "RESERVE_UNKNOWN","RESERVE_UNCERTAIN","RESERVE_UNKNOWN_WAITING","RESERVE_UNKNOWN_DISCHARGING","BATTERY_DRAWDOWN","EXCESSIVE_LOAD"))
            assertNotEquals(r, Reasons.explain(r))
    }
    @Test fun keepOnDoesNotNeedPumpOrReserveEvidence() =
        assertEquals(Action.HOLD, run(snap(closed = true, pump = PumpEvidence.UNKNOWN, reserve = null), Intent.KEEP_ON).action)

    @Test fun keepOffKeepsTheRequestedModeButIsInhibitedWithoutClearPumpEvidence() {
        for (e in PumpEvidence.values().filter { it != PumpEvidence.CLEAR }) {
            val d = run(snap(closed = true, ext = 100.0, pump = e), Intent.KEEP_OFF)
            assertEquals("$e", Action.ALERT_ONLY, d.action); assertFalse(d.actuate)
            assertEquals(listOf("MANUAL_OFF", "PUMP_EVIDENCE_${e.name}"), d.reasons)
        }
        assertEquals(Action.REQUEST_OFF, run(snap(closed = true, ext = 100.0, pump = PumpEvidence.CLEAR), Intent.KEEP_OFF).action)
    }
    @Test fun keepOffWithAHeavyOrUnknownLoadStaysInhibited() {
        assertEquals("HEAVY_LOAD_ACTIVE", run(snap(closed = true, ext = 1600.0, pump = PumpEvidence.CLEAR), Intent.KEEP_OFF).reasons[1])
        assertEquals("EXTERNAL_LOAD_UNKNOWN", run(snap(closed = true, ext = null, pump = PumpEvidence.CLEAR), Intent.KEEP_OFF).reasons[1])
    }
    @Test fun keepOffWithGridAlreadyOffNeedsNothing() = assertEquals(Action.HOLD, run(snap(closed = false, pump = PumpEvidence.UNKNOWN), Intent.KEEP_OFF).action)
}
