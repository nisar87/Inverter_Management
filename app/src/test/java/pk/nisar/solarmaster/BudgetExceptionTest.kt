package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*

/** GAP-07 / AUD-10: the owner's audited budget exception. */
class BudgetExceptionTest {
    private val t = 1_800_000_000_000L
    private fun ex(upTo: Long = 19_000, opened: Long = t, hours: Long = 2, meter: Int = 0, closed: Boolean = false) =
        BudgetException("bx-00000001", meter, upTo, "Pump repair", opened, opened + hours * 3_600_000L, closed)

    @Test fun onlyAShortExceptionForOneMeterUpToTheBilledCeilingIsValid() {
        assertTrue(BudgetExceptions.valid(ex()))
        assertFalse("above 200 kWh", BudgetExceptions.valid(ex(upTo = 20_001)))
        assertFalse("not above the operational target", BudgetExceptions.valid(ex(upTo = 17_000)))
        assertFalse("longer than 48 h", BudgetExceptions.valid(ex(hours = 49)))
        assertFalse(BudgetExceptions.valid(ex().copy(reason = " ")))
        assertFalse(BudgetExceptions.valid(ex(meter = 2)))
    }

    @Test fun anExceptionIsInForceOnlyForItsMeterWhileOpenAndNotClosed() {
        val e = ex()
        assertSame(e, BudgetExceptions.inForce(listOf(e), 0, t + 1))
        assertNull("other meter", BudgetExceptions.inForce(listOf(e), 1, t + 1))
        assertNull("expired", BudgetExceptions.inForce(listOf(e), 0, t + 2 * 3_600_000L))
        assertNull("not yet open", BudgetExceptions.inForce(listOf(e), 0, t - 1))
        assertNull("closed", BudgetExceptions.inForce(listOf(e.copy(closed = true)), 0, t + 1))
    }

    @Test fun theRemainingAllowanceUsesTheExceptionCeilingButNeverAbove200() {
        val a = MeterAllowance(WindowUsage(17_500, 0, true), WindowUsage(17_400, 0, true), null)
        assertEquals(0L, a.remaining); assertEquals(1_500L, a.remaining(19_000)); assertEquals(2_500L, a.remaining(25_000))
    }

    private fun snap(exception: Long?) = Snapshot(30, 30, false, 100.0, 900.0, 80.0, 0.0, 0, true, false, false, 15, 60, 0,
        Commissioning.AUTO_ENABLED, 15, openCause = OpenCause.CONTROLLER_CONFIRMED, exceptionRemainingHundredths = exception)

    @Test fun keepOnOverBudgetIsAllowedOnlyUnderAnExceptionAndAutoNeverUsesIt() {
        assertEquals(Action.ALERT_ONLY, EnergyDecisionEngine.evaluate(snap(null), Intent.KEEP_ON).action)
        val d = EnergyDecisionEngine.evaluate(snap(1_500), Intent.KEEP_ON)
        assertEquals(Action.REQUEST_ON, d.action); assertTrue("BUDGET_EXCEPTION" in d.reasons)
        assertEquals("an exhausted exception does not help", Action.ALERT_ONLY, EnergyDecisionEngine.evaluate(snap(0), Intent.KEEP_ON).action)
        assertNotEquals("automatic decisions ignore the exception", listOf("BUDGET_EXCEPTION"), EnergyDecisionEngine.evaluate(snap(1_500), Intent.AUTO).reasons.filter { it == "BUDGET_EXCEPTION" })
    }

    @Test fun theExceptionLiftsOnlyTheBudgetInterlockNeverAnyOther() {
        val base = InterlockEvidence(true, true, false, 20, 0, false, null, OpenCause.CONTROLLER_CONFIRMED, 0.0, PumpEvidence.CLEAR, false, 0, true,
            60, 0, true, 0.0, CommissioningFacts(motorRestartVerified = true, recoveryPolicyApproved = true))
        assertTrue("METER_LOCKED" in CommandInterlocks.check(true, base))
        assertFalse("METER_LOCKED" in CommandInterlocks.check(true, base.copy(exceptionRemainingHundredths = 1_500)))
        val other = CommandInterlocks.check(true, base.copy(exceptionRemainingHundredths = 1_500, commissioning = CommissioningFacts.NONE, openCause = OpenCause.EXTERNAL_UNEXPLAINED))
        assertTrue("MOTOR_RESTART_UNVERIFIED" in other); assertTrue("OPEN_CAUSE_EXTERNAL_UNEXPLAINED" in other)
        assertTrue("an unknown baseline is never lifted", "METER_LOCKED" in CommandInterlocks.check(true, base.copy(baselineKnown = false, exceptionRemainingHundredths = 1_500)))
    }

    // ---- FINAL-06
    @Test fun closingTheNewestExceptionNeverRevivesAnOlderOne() {
        val older = ex().copy(id = "bx-00000001", openedAtMs = t, expiresAtMs = t + 40 * 3_600_000L)
        val newer = ex().copy(id = "bx-00000002", openedAtMs = t + 1_000, expiresAtMs = t + 2 * 3_600_000L)
        assertEquals(newer, BudgetExceptions.inForce(listOf(older, newer), 0, t + 2_000))
        assertNull(BudgetExceptions.inForce(listOf(older, newer.copy(closed = true)), 0, t + 2_000))
        assertNull("nor after the newer one expires", BudgetExceptions.inForce(listOf(older, newer), 0, t + 3 * 3_600_000L))
    }

    @Test fun anExceptionSeenExpiredNeverCountsAgainAfterAClockRollback() {
        val e = ex()
        val retired = BudgetExceptions.newlyRetired(listOf(e), t + 3 * 3_600_000L)
        assertTrue(e.id in retired)
        assertNull("the clock went back into the window", BudgetExceptions.inForce(listOf(e), 0, t + 1, retired = retired))
        assertNull("an untrusted clock never activates one", BudgetExceptions.inForce(listOf(e), 0, t + 1, clockTrusted = false))
    }

    @Test fun anExceptionCountsOnlyForTheAccountAndPeriodItWasOpenedFor() {
        val e = ex().copy(accountEpoch = "a".repeat(32), periodStart = "2026-11-28")
        assertEquals(e, BudgetExceptions.inForce(listOf(e), 0, t + 1, "a".repeat(32), "2026-11-28"))
        assertNull("account replaced", BudgetExceptions.inForce(listOf(e), 0, t + 1, "b".repeat(32), "2026-11-28"))
        assertNull("new billing period", BudgetExceptions.inForce(listOf(e), 0, t + 1, "a".repeat(32), "2026-12-28"))
    }
}
