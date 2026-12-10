package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*

/** GAP-09: one explanation per decision, from the same snapshot, naming the deciding reason and what would change it. */
class DecisionBriefTest {
    private fun snap(solar: Double = 100.0, reserve: Double? = 80.0, closed: Boolean = true) =
        Snapshot(30, 30, closed, solar, 650.0, reserve, 0.0, 10_000, true, false, false, 15, 60, 0, Commissioning.SIMULATION, 15,
            reserveLowPct = reserve, reserveRequiredPct = 50.0, pumpEvidence = PumpEvidence.CLEAR, openCause = OpenCause.CONTROLLER_CONFIRMED)

    @Test fun theBriefFollowsTheEnginesOwnDecision() {
        val p = Policy(); val s = snap()
        val d = EnergyDecisionEngine.evaluate(s, Intent.AUTO, p)
        val b = DecisionBriefs.build(d, s, Intent.AUTO, p, 1L)
        assertEquals(d.reasons, b.codes)
        assertTrue(b.action.endsWith("(simulation)"))
        assertTrue(b.whatWouldChange.contains("${p.solarOffW.toInt()} W"))
    }

    @Test fun aSafetyInterlockIsTheReasonShownEvenWhenOtherReasonsCameFirst() {
        val d = Decision(Action.ALERT_ONLY, listOf("INTERLOCK", "IL_DWELL", "IL_MOTOR_RESTART_UNVERIFIED", "MANUAL_ON"), false)
        val b = DecisionBriefs.build(d, snap(closed = false), Intent.KEEP_ON, Policy(), 1L)
        assertEquals(Reasons.explain("IL_MOTOR_RESTART_UNVERIFIED"), b.reason)
        assertTrue(b.whatWouldChange.contains("electrician"))
    }

    @Test fun everyEngineAndInterlockReasonGetsAnExplanationAndANextStep() {
        val p = Policy()
        val codes = Reasons.text.keys + Reasons.interlock.keys.map { "IL_$it" }
        for (c in codes) {
            val b = DecisionBriefs.build(Decision(Action.HOLD, listOf(c), false), snap(), Intent.AUTO, p, 1L)
            assertTrue("no text for $c", b.reason.isNotBlank() && b.reason != c)
            assertTrue(b.whatWouldChange.isNotBlank())
        }
    }
}
