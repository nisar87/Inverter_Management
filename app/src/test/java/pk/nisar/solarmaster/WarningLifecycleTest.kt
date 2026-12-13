package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*

/** Warnings: each appears once, repeats only on its schedule, survives gaps in the data, and tells the owner when it clears. */
class WarningLifecycleTest {
    private val min = 60_000L

    private fun run(timeline: (Int) -> AlertCondition, minutes: Int = 40): List<Pair<Int, AlertTransition>> {
        var latch = AlertLatch(false, 0, 0); val out = ArrayList<Pair<Int, AlertTransition>>()
        for (m in 1..minutes) {
            val step = AlertStatePolicy.evaluate(latch, timeline(m), m * min, 5 * min, 10 * min); latch = step.state
            if (step.transition != AlertTransition.NONE) out += m to step.transition
        }
        return out
    }

    @Test fun aWarningStartsOnceRepeatsOnScheduleAndClearsOnce() {
        val seen = run({ m -> if (m in 1..24) AlertCondition.ACTIVE else AlertCondition.CLEAR })
        assertEquals(listOf(6 to AlertTransition.START, 16 to AlertTransition.REPEAT, 25 to AlertTransition.RECOVERED), seen)
    }

    @Test fun missingReadingsNeitherClearNorDoubleTheWarning() {
        val seen = run({ m -> when (m) { in 1..7 -> AlertCondition.ACTIVE; in 8..10 -> AlertCondition.UNKNOWN; in 11..24 -> AlertCondition.ACTIVE; else -> AlertCondition.CLEAR } })
        assertEquals(listOf(6 to AlertTransition.START, 16 to AlertTransition.REPEAT, 25 to AlertTransition.RECOVERED), seen)
    }

    @Test fun aShortBlipNeverWarns() {
        assertTrue(run({ m -> if (m in 3..5) AlertCondition.ACTIVE else AlertCondition.CLEAR }).isEmpty())
    }

    @Test fun aSilencedWarningStaysSilentAndKeepsNoState() {
        val s = AlertStatePolicy.evaluate(AlertLatch(true, 10, 10), AlertCondition.ACTIVE, 99 * min, 5 * min, 10 * min, enabled = false)
        assertEquals(AlertTransition.NONE, s.transition); assertFalse(s.state.active)
    }

    @Test fun backupRefusalWordingNamesTheTrueReason() {
        val foreign = ArchiveRefusal.text("inst-someone-else", "standalone")
        val ownBeforeLink = ArchiveRefusal.text("standalone", "standalone")
        val unnamed = ArchiveRefusal.text("", "standalone")
        assertTrue(foreign.contains("another installation"))
        assertFalse("an archive this phone made before it was linked is not 'another installation'", ownBeforeLink.contains("another installation"))
        assertTrue(ownBeforeLink.contains("before the phone was linked"))
        assertTrue(unnamed.contains("does not say which installation"))
        for (t in listOf(foreign, ownBeforeLink, unnamed)) assertTrue("every refusal tells the owner what to do", t.contains("Set up backups for this installation"))
    }
}
