package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.BreakerRecord
import pk.nisar.solarmaster.core.OpenCause

/** CP1-03: adversarial cases for the breaker history behind dwell, transition counts and the open cause. */
class BreakerRecordTest {
    private val t0 = 1_800_000_000_000L
    private val min = 60_000L
    private fun watched(from: Long, to: Long, closed: Boolean, rec: BreakerRecord = BreakerRecord("i-1|eq"), step: Long = 2 * min): BreakerRecord {
        var r = rec; var t = from
        while (t <= to) { r = r.observe(t, closed, 0); t += step }
        return r
    }

    @Test fun nothingIsKnownBeforeTheRecordCoversWhatEachLimitNeeds() {
        val r = BreakerRecord("i-1|eq").observe(t0, true, 0)
        assertNull("one reading says nothing about the last change", r.minutesSinceSwitch(t0, 10))
        assertNull(r.transitionsLastHour(t0))
        val tenMinutes = watched(t0, t0 + 10 * min, true)
        assertEquals(10, tenMinutes.minutesSinceSwitch(t0 + 10 * min, 10))
        assertNull("ten minutes do not cover an hour: the count is unknown, not zero", tenMinutes.transitionsLastHour(t0 + 10 * min))
        val hour = watched(t0, t0 + 60 * min, true)
        assertEquals(0, hour.transitionsLastHour(t0 + 60 * min))
    }

    @Test fun aGapBreaksContinuityAndAChangeSeenAcrossItCountsAsJustNow() {
        val hour = watched(t0, t0 + 60 * min, true)
        val afterGap = hour.observe(t0 + 90 * min, false, 0)                       // 30 min without readings, now open
        assertEquals("the change happened at an unknown time: counted as now", 0, afterGap.minutesSinceSwitch(t0 + 90 * min, 10))
        assertNull("coverage restarted", afterGap.transitionsLastHour(t0 + 90 * min))
        assertEquals("an opening first seen after a gap is unexplained", OpenCause.UNKNOWN, afterGap.openCauseNow(t0 + 90 * min))
    }

    @Test fun aPersistedOpenCauseIsNeverCarriedOverAGap() {
        val open = watched(t0, t0 + 20 * min, true).observe(t0 + 22 * min, false, 0)
        assertEquals(OpenCause.EXTERNAL_UNEXPLAINED, open.openCauseNow(t0 + 22 * min))
        assertEquals("readings stopped: the cause is no longer known", OpenCause.UNKNOWN, open.openCauseNow(t0 + 30 * min))
        val resumed = BreakerRecord.load(open.encode(), "i-1|eq").observe(t0 + 60 * min, false, 0)
        assertEquals("reloaded after a restart and a gap", OpenCause.UNKNOWN, resumed.openCauseNow(t0 + 60 * min))
    }

    @Test fun aTripReportOnlyMakesTheCauseMoreSerious() {
        val open = watched(t0, t0 + 20 * min, true).observe(t0 + 22 * min, false, 0)
        val trip = open.observe(t0 + 24 * min, false, 4)
        assertEquals(OpenCause.TRIP_SUSPECTED, trip.openCauseNow(t0 + 24 * min))
        assertEquals(OpenCause.TRIP_SUSPECTED, trip.observe(t0 + 26 * min, false, 0).openCauseNow(t0 + 26 * min))
    }

    @Test fun anotherInstallationOrAReplacedBreakerStartsFromNothing() {
        val hour = watched(t0, t0 + 60 * min, true)
        val text = hour.encode()
        assertEquals(0, BreakerRecord.load(text, "i-1|eq").transitionsLastHour(t0 + 60 * min))
        val moved = BreakerRecord.load(text, "i-2|eq")
        assertNull(moved.transitionsLastHour(t0 + 60 * min)); assertNull(moved.minutesSinceSwitch(t0 + 60 * min, 10))
        assertNull(BreakerRecord.load(text, "i-1|eq2").transitionsLastHour(t0 + 60 * min))
        assertNull(BreakerRecord.load("garbage|x", "i-1|eq").lastSeenMs)
    }

    @Test fun aClockThatRunsBackwardsBreaksContinuity() {
        val hour = watched(t0, t0 + 60 * min, true)
        val back = hour.observe(t0 + 30 * min, true, 0)
        assertNull(back.transitionsLastHour(t0 + 30 * min)); assertNull(back.minutesSinceSwitch(t0 + 30 * min, 10))
    }

    @Test fun changesAreCountedOnlyWithinTheHourAndSurviveARestart() {
        var r = watched(t0, t0 + 60 * min, true)
        r = r.observe(t0 + 62 * min, false, 0); r = r.observe(t0 + 64 * min, true, 0)
        val again = BreakerRecord.load(r.encode(), "i-1|eq")
        assertEquals(2, again.transitionsLastHour(t0 + 64 * min)); assertEquals(0, again.minutesSinceSwitch(t0 + 64 * min, 10))
        val later = watched(t0 + 66 * min, t0 + 130 * min, true, again)
        assertEquals(0, later.transitionsLastHour(t0 + 130 * min))
    }
}
