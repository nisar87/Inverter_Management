package pk.nisar.solarmaster.core

import org.junit.Assert.*
import org.junit.Test

class ProblemHoldTest {
    @Test fun oneFailedPollDoesNotShow() {
        val h = ProblemHold()
        assertFalse(h.shown(true, 0)); assertFalse(h.shown(true, 5_000))
        assertFalse(h.shown(false, 10_000))
    }
    @Test fun problemAfterSixtySecondsShows() {
        val h = ProblemHold()
        assertFalse(h.shown(true, 0)); assertFalse(h.shown(true, 59_000))
        assertTrue(h.shown(true, 70_000))
    }
    @Test fun recoveryIsImmediateAndRestartsTheClock() {
        val h = ProblemHold()
        h.shown(true, 0); assertTrue(h.shown(true, 70_000))
        assertFalse(h.shown(false, 71_000))
        assertFalse(h.shown(true, 72_000)); assertFalse(h.shown(true, 100_000))
    }
    @Test fun longStaleStaysShown() {
        val h = ProblemHold()
        h.shown(true, 0)
        for (t in 60_000L..600_000L step 60_000L) assertTrue(h.shown(true, t))
    }
}
