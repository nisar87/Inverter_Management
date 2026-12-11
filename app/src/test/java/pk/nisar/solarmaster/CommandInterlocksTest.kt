package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*

/** AUD-02 / GAP-02: every breaker command re-checks the same evidence, manual or automatic, and unknown evidence holds. */
class CommandInterlocksTest {
    /** Evidence under which ONE command would be allowed, given commissioning. Each test changes one thing. */
    private fun ok(on: Boolean, commissioned: Boolean = true) = InterlockEvidence(
        authorityCurrent = true, intentGenerationCurrent = true,
        breakerClosed = !on, breakerAgeSec = 20, faultBits = 0, prepaidOn = false, prepaidKwh = null,
        openCause = OpenCause.CONTROLLER_CONFIRMED, externalLoadW = 0.0, pumpEvidence = PumpEvidence.CLEAR,
        otherCommandUnresolved = false, remainingHundredths = 5_000, baselineKnown = true,
        minutesSinceSwitch = 60, transitionsLastHour = 0, clockTrusted = true, measuredW = 0.0,
        commissioning = if (commissioned) CommissioningFacts(motorRestartVerified = true, recoveryPolicyApproved = true) else CommissioningFacts.NONE,
        reserveLowPct = 80.0, reserveRequiredPct = 50.0, runwayMin = 300)

    private fun check(on: Boolean, e: InterlockEvidence) = CommandInterlocks.check(on, e)

    @Test fun fullyEvidencedCommandsPassInBothDirections() {
        assertEquals(emptyList<String>(), check(true, ok(true)))
        assertEquals(emptyList<String>(), check(false, ok(false)))
    }

    @Test fun inThisBuildClosingIsAlwaysHeldBecauseMotorRestartIsNotCommissioned() {
        assertEquals(listOf("MOTOR_RESTART_UNVERIFIED"), check(true, ok(true, commissioned = false)))
        assertEquals(CommissioningFacts(false, false), CommissioningFacts.NONE)
    }

    @Test fun authorityAndIntentGenerationMustBeConfirmedNotAssumed() {
        for (v in listOf(false, null)) {
            assertTrue("AUTHORITY_NOT_CURRENT" in check(true, ok(true).copy(authorityCurrent = v)))
            assertTrue("INTENT_GENERATION_STALE" in check(false, ok(false).copy(intentGenerationCurrent = v)))
        }
    }

    @Test fun staleOrMissingBreakerStateHoldsAndASendThatChangesNothingIsRefused() {
        assertTrue("BREAKER_STATE_UNKNOWN" in check(true, ok(true).copy(breakerClosed = null)))
        assertTrue("BREAKER_STATE_UNKNOWN" in check(true, ok(true).copy(breakerAgeSec = null)))
        assertTrue("BREAKER_STATE_UNKNOWN" in check(true, ok(true).copy(breakerAgeSec = 181)))
        assertTrue("BREAKER_STATE_UNKNOWN" in check(true, ok(true).copy(breakerAgeSec = -1)))
        assertTrue("ALREADY_IN_STATE" in check(true, ok(true).copy(breakerClosed = true)))
    }

    @Test fun faultAndPrepaidStatusMustBeKnown() {
        assertTrue("FAULT_STATE_UNKNOWN" in check(false, ok(false).copy(faultBits = null)))
        assertTrue("BREAKER_FAULT" in check(true, ok(true).copy(faultBits = 4)))
        assertTrue("PREPAID_STATE_UNKNOWN" in check(true, ok(true).copy(prepaidOn = null)))
        assertTrue("PREPAID_STATE_UNKNOWN" in check(true, ok(true).copy(prepaidOn = true, prepaidKwh = null)))
        assertTrue("PREPAID_STATE_UNKNOWN" in check(true, ok(true).copy(prepaidOn = true, prepaidKwh = Double.NaN)))
        assertTrue("PREPAID_LOW" in check(true, ok(true).copy(prepaidOn = true, prepaidKwh = 9.9)))
        assertEquals(emptyList<String>(), check(true, ok(true).copy(prepaidOn = true, prepaidKwh = 10.0)))
    }

    @Test fun anUnresolvedOrUnreadableEarlierCommandBlocksANewOne() {
        assertTrue("UNRESOLVED_COMMAND" in check(true, ok(true).copy(otherCommandUnresolved = true)))
        assertTrue("COMMAND_STATE_UNKNOWN" in check(false, ok(false).copy(otherCommandUnresolved = null)))
    }

    @Test fun dwellTransitionsAndClockIntegrityApplyToEveryCommand() {
        assertTrue("DWELL" in check(true, ok(true).copy(minutesSinceSwitch = 9)))
        assertTrue("clock rollback gives a negative interval", "DWELL" in check(true, ok(true).copy(minutesSinceSwitch = -5)))
        assertTrue("TRANSITION_LIMIT" in check(false, ok(false).copy(transitionsLastHour = 2)))
        assertTrue("TRANSITION_STATE_UNKNOWN" in check(false, ok(false).copy(transitionsLastHour = null)))
        assertTrue("CLOCK_UNTRUSTED" in check(true, ok(true).copy(clockTrusted = false)))
        assertTrue("CLOCK_UNTRUSTED" in check(true, ok(true).copy(clockTrusted = null)))
    }

    @Test fun onlyAControllerConfirmedOpeningOrACommissionedOutageRecoveryMayBeClosed() {
        for (c in listOf(OpenCause.EXTERNAL_UNEXPLAINED, OpenCause.TRIP_SUSPECTED, OpenCause.UNKNOWN))
            assertTrue(c.name, "OPEN_CAUSE_${c.name}" in check(true, ok(true).copy(openCause = c)))
        assertEquals(emptyList<String>(), check(true, ok(true).copy(openCause = OpenCause.POWER_RESTORE)))
        val notCommissioned = ok(true).copy(openCause = OpenCause.POWER_RESTORE,
            commissioning = CommissioningFacts(motorRestartVerified = true, recoveryPolicyApproved = false))
        assertEquals(listOf("RECOVERY_NOT_COMMISSIONED"), check(true, notCommissioned))
        assertTrue("open cause does not matter for opening", check(false, ok(false).copy(openCause = OpenCause.UNKNOWN)).isEmpty())
    }

    @Test fun closingNeedsMeterEligibility() {
        assertTrue("METER_LOCKED" in check(true, ok(true).copy(remainingHundredths = 0)))
        assertTrue("METER_LOCKED" in check(true, ok(true).copy(remainingHundredths = null, baselineKnown = false)))
        assertTrue("opening never needs budget", check(false, ok(false).copy(remainingHundredths = 0)).isEmpty())
    }

    @Test fun openingNeedsPositiveEvidenceThatNoGridOnlyLoadIsRunning() {
        assertTrue("EXTERNAL_LOAD_UNKNOWN" in check(false, ok(false).copy(externalLoadW = null)))
        assertTrue("EXTERNAL_LOAD_UNKNOWN" in check(false, ok(false).copy(externalLoadW = -1.0)))
        assertTrue("HEAVY_LOAD_ACTIVE" in check(false, ok(false).copy(externalLoadW = 2700.0)))
        for (p in PumpEvidence.values().filter { it != PumpEvidence.CLEAR })
            assertTrue(p.name, "PUMP_EVIDENCE_${p.name}" in check(false, ok(false).copy(pumpEvidence = p)))
    }

    @Test fun aBreakerReportingOpenWhileCarryingPowerIsContradictory() {
        assertTrue("EVIDENCE_CONTRADICTORY" in check(true, ok(true).copy(measuredW = 870.0)))
        assertTrue("EVIDENCE_CONTRADICTORY" in check(true, ok(true).copy(measuredW = Double.NaN)))
        assertEquals(emptyList<String>(), check(true, ok(true).copy(measuredW = 12.0)))
    }

    @Test fun manualAndAutomaticCommandsMeetTheSameChecks() {
        // There is no manual bypass in the API: the same evidence gives the same answer whoever asked.
        val e = ok(true).copy(openCause = OpenCause.TRIP_SUSPECTED)
        val auto = CommandInterlocks.apply(Decision(Action.REQUEST_ON, listOf("RESERVE_NEEDED"), true), e)
        val manual = CommandInterlocks.apply(Decision(Action.REQUEST_ON, listOf("MANUAL_ON"), true), e)
        for (d in listOf(auto, manual)) {
            assertEquals(Action.ALERT_ONLY, d.action); assertFalse(d.actuate)
            assertEquals("INTERLOCK", d.reasons.first()); assertTrue("IL_OPEN_CAUSE_TRIP_SUSPECTED" in d.reasons)
        }
    }

    @Test fun waitingInterlocksHoldWhileSafetyInterlocksAlert() {
        val dwell = CommandInterlocks.apply(Decision(Action.REQUEST_OFF, listOf("SOLAR_SUFFICIENT"), true), ok(false).copy(minutesSinceSwitch = 2))
        assertEquals(Action.HOLD, dwell.action); assertFalse(dwell.actuate)
        val pump = CommandInterlocks.apply(Decision(Action.REQUEST_OFF, listOf("SOLAR_SUFFICIENT"), true), ok(false).copy(faultBits = 1))
        assertEquals(Action.ALERT_ONLY, pump.action)
        val hold = Decision(Action.HOLD, listOf("DWELL"), false)
        assertSame("non-commands pass through unchanged", hold, CommandInterlocks.apply(hold, ok(true).copy(authorityCurrent = null)))
    }

    @Test fun everyInterlockReasonHasPlainText() {
        val codes = mutableSetOf<String>()
        val variants = listOf<(InterlockEvidence) -> InterlockEvidence>(
            { it }, { it.copy(authorityCurrent = null, intentGenerationCurrent = null, breakerClosed = null, faultBits = null, prepaidOn = null,
                otherCommandUnresolved = null, clockTrusted = null, transitionsLastHour = null, externalLoadW = null,
                minutesSinceSwitch = null, reserveLowPct = null, runwayMin = null) },
            { it.copy(faultBits = 1, prepaidOn = true, prepaidKwh = 1.0, otherCommandUnresolved = true, minutesSinceSwitch = 1, transitionsLastHour = 9,
                reserveLowPct = 30.0, runwayMin = 20,
                measuredW = 900.0, remainingHundredths = 0, externalLoadW = 3000.0, commissioning = CommissioningFacts.NONE) },
            { it.copy(breakerClosed = !it.breakerClosed!!) })
        for (on in listOf(true, false)) for (v in variants) {
            for (c in OpenCause.values()) codes += check(on, v(ok(on)).copy(openCause = c))
            for (p in PumpEvidence.values()) codes += check(on, v(ok(on)).copy(pumpEvidence = p))
        }
        codes += CommandInterlocks.check(true, ok(true).copy(openCause = OpenCause.POWER_RESTORE, commissioning = CommissioningFacts(true, false)))
        val missing = codes.filter { Reasons.interlock[it] == null }
        assertTrue("No text for $missing", missing.isEmpty())
        assertTrue(codes.size >= 25)
        assertTrue(Reasons.explain("IL_DWELL").contains("Waiting"))
    }

    // --- Open-cause classification ---

    @Test fun openCauseIsClassifiedFromWhatWasActuallyObserved() {
        val now = 10_000_000L
        assertEquals(OpenCause.UNKNOWN, OpenCauseClassifier.classify(now, null, now - 60_000, null, null))
        assertEquals(OpenCause.TRIP_SUSPECTED, OpenCauseClassifier.classify(now, 2, now - 60_000, now - 30_000, null))
        assertEquals("seen closed a minute ago, now open, nobody here commanded it",
            OpenCause.EXTERNAL_UNEXPLAINED, OpenCauseClassifier.classify(now, 0, now - 60_000, null, null))
        assertEquals(OpenCause.CONTROLLER_CONFIRMED, OpenCauseClassifier.classify(now, 0, now - 90_000, now - 30_000, null))
        assertEquals("closed again after our command: our command no longer explains this opening",
            OpenCause.EXTERNAL_UNEXPLAINED, OpenCauseClassifier.classify(now, 0, now - 10_000, now - 30_000, null))
        assertEquals("never seen closed", OpenCause.UNKNOWN, OpenCauseClassifier.classify(now, 0, null, null, null))
        assertEquals("a gap without positive outage evidence", OpenCause.UNKNOWN, OpenCauseClassifier.classify(now, 0, now - 3_600_000, null, null))
        assertEquals(OpenCause.UNKNOWN, OpenCauseClassifier.classify(now, 0, now - 3_600_000, null, false))
        assertEquals(OpenCause.POWER_RESTORE, OpenCauseClassifier.classify(now, 0, now - 3_600_000, null, true))
        assertEquals("a future timestamp is not evidence", OpenCause.UNKNOWN, OpenCauseClassifier.classify(now, 0, now + 60_000, null, null))
        assertEquals("a future command is not evidence", OpenCause.EXTERNAL_UNEXPLAINED, OpenCauseClassifier.classify(now, 0, now - 60_000, now + 1, null))
    }

    // --- Clock integrity ---

    @Test fun aSteadyClockIsTrusted() {
        val c = ClockIntegrity()
        var wall = 1_800_000_000_000L; var mono = 1_000L
        repeat(10) { assertTrue(c.observe(wall, mono)); wall += 120_000; mono += 120_000 }
    }

    @Test fun aWallClockStepIsUntrustedForTheQuarantineThenTrustedAgain() {
        val c = ClockIntegrity()
        val wall = 1_800_000_000_000L
        assertTrue(c.observe(wall, 0))
        assertFalse("rolled back an hour", c.observe(wall - 3_600_000, 60_000))
        assertFalse(c.observe(wall - 3_480_000, 180_000))
        assertTrue(c.observe(wall - 3_600_000 + ClockIntegrity.QUARANTINE_MS + 120_000, 60_000 + ClockIntegrity.QUARANTINE_MS + 120_000))
        val d = ClockIntegrity(); assertTrue(d.observe(wall, 0)); assertFalse("jumped forward", d.observe(wall + 7_200_000, 60_000))
    }

    @Test fun aRollbackWhileTheAppWasStoppedIsCaughtAtTheNextStart() {
        val first = ClockIntegrity(); first.observe(1_800_000_000_000L, 5_000)
        val restarted = ClockIntegrity(persistedWallMs = first.newestWallMs())
        assertFalse(restarted.observe(1_800_000_000_000L - 86_400_000, 1_000))
        assertEquals("the newest time is kept, never lowered", 1_800_000_000_000L, restarted.newestWallMs())
        assertTrue(ClockIntegrity(persistedWallMs = 1_800_000_000_000L).observe(1_800_000_030_000L, 1_000))
    }

    @Test fun anImplausibleWallClockAndAMonotonicStepBackAreNotTrusted() {
        assertFalse(ClockIntegrity().observe(1_000_000_000_000L, 0))
        val c = ClockIntegrity(); assertTrue(c.observe(1_800_000_000_000L, 50_000))
        assertFalse(c.observe(1_800_000_001_000L, 10_000))
    }

    // ---- CP1-03
    @Test fun anUnknownTimeSinceTheLastChangeHoldsInBothDirections() {
        assertTrue("DWELL_UNKNOWN" in check(true, ok(true).copy(minutesSinceSwitch = null)))
        assertTrue("DWELL_UNKNOWN" in check(false, ok(false).copy(minutesSinceSwitch = null)))
    }

    @Test fun openingNeedsAKnownSufficientReserveAndRunwayEvenForAnOwnersRequest() {
        assertTrue("RESERVE_UNKNOWN" in check(false, ok(false).copy(reserveLowPct = null)))
        assertTrue("RESERVE_UNKNOWN" in check(false, ok(false).copy(reserveLowPct = Double.NaN)))
        assertTrue("below the dynamic requirement", "RESERVE_LOW" in check(false, ok(false).copy(reserveLowPct = 55.0, reserveRequiredPct = 60.0)))
        assertTrue("never below the policy level", "RESERVE_LOW" in check(false, ok(false).copy(reserveLowPct = 40.0, reserveRequiredPct = 10.0)))
        assertTrue("RUNWAY_UNKNOWN" in check(false, ok(false).copy(runwayMin = null)))
        assertTrue("RUNWAY_SHORT" in check(false, ok(false).copy(runwayMin = 119)))
        assertTrue("closing does not depend on the battery", check(true, ok(true).copy(reserveLowPct = null, runwayMin = null)).isEmpty())
        val manualOff = CommandInterlocks.apply(Decision(Action.REQUEST_OFF, listOf("MANUAL_OFF"), false), ok(false).copy(runwayMin = 30))
        assertEquals(Action.HOLD, manualOff.action); assertTrue("IL_RUNWAY_SHORT" in manualOff.reasons)
    }

    @Test fun runwayIsTheLowerBoundEnergyAboveTheFloorAtTheObservedLoad() {
        assertEquals(144, Runway.minutes(50.0, 20.0, 4_800.0, 600.0))           // 30 % of 4.8 kWh = 1440 Wh at 600 W
        assertEquals(0, Runway.minutes(15.0, 20.0, 4_800.0, 600.0))
        assertNull(Runway.minutes(null, 20.0, 4_800.0, 600.0)); assertNull(Runway.minutes(50.0, 20.0, null, 600.0))
        assertNull(Runway.minutes(50.0, 20.0, 4_800.0, null)); assertNull(Runway.minutes(50.0, 20.0, 4_800.0, Double.NaN))
        assertNull(Runway.minutes(150.0, 20.0, 4_800.0, 600.0)); assertNull(Runway.minutes(50.0, 20.0, 0.0, 600.0))
    }
}
