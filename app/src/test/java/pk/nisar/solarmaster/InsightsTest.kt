package pk.nisar.solarmaster

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import pk.nisar.solarmaster.core.Insights
import pk.nisar.solarmaster.core.Outage
import pk.nisar.solarmaster.data.DayUsage

class InsightsTest {
    private fun day(pvB: Double, gB: Double, bl: Double) = DayUsage("d", 0.0, pvB, gB, bl, 0.0, 0.0, 0.0, 0.0)

    @Test fun backupHours() {
        // 5040 Wh bank, 70% -> 50% above the floor, 85% efficient, 500 W: 0.5*5040*0.85/500 = 4.284
        assertEquals(4.284, Insights.backupHours(70.0, 500.0, 5040.0, 20.0)!!, 0.001)
        assertNull(Insights.backupHours(70.0, 5.0, 5040.0, 20.0))
        assertEquals(0.0, Insights.backupHours(15.0, 500.0, 5040.0, 20.0)!!, 0.0)
    }

    @Test fun solarPerformance() {
        assertEquals(50.0, Insights.solarPerformancePct(10.0, listOf(8.0, 20.0, 15.0))!!, 0.001)
        assertNull(Insights.solarPerformancePct(10.0, emptyList()))
    }

    @Test fun roundTripNeedsData() {
        assertNull(Insights.roundTrip(listOf(day(1.0, 1.0, 1.0))))
        val r = Insights.roundTrip(List(10) { day(2.0, 1.0, 2.4) })!!
        assertEquals(0.8, r, 0.001)
        assertEquals("Good", Insights.roundTripLabel(r))
        assertEquals("Not enough data yet", Insights.roundTripLabel(null))
    }

    @Test fun outageStatsAndStorage() {
        val list = listOf(Outage(1_000, 3_600_000), Outage(2_000, 1_800_000), Outage(10, 600_000))
        val st = Insights.outageStats(list, 500)
        assertEquals(2, st.count); assertEquals(90, st.totalMin); assertEquals(60, st.longestMin); assertEquals(45, st.avgMin)
        assertEquals(list, Insights.decodeOutages(Insights.encodeOutages(list)))
        assertEquals(0, Insights.outageStats(emptyList(), 0).count)
    }

    @Test fun trendCompareWeeks() {
        val v = List(7) { 10.0 } + List(7) { 12.0 }
        val t = Insights.trend(v)
        assertEquals(20.0, t.pct!!, 0.001)
        assertNull(Insights.trend(List(5) { 3.0 }).pct)
        assertNotNull(t)
    }
}

class PvMaxAndGapTest {
    @org.junit.Test fun dailyMaximumKeepsTheHighest() {
        var log = pk.nisar.solarmaster.core.PvMax.update("", "2026-12-08", 338.7)
        log = pk.nisar.solarmaster.core.PvMax.update(log, "2026-12-08", 474.2)
        log = pk.nisar.solarmaster.core.PvMax.update(log, "2026-12-08", 455.6)
        log = pk.nisar.solarmaster.core.PvMax.update(log, "2026-12-09", 300.0)
        val p = pk.nisar.solarmaster.core.PvMax.parse(log)
        org.junit.Assert.assertEquals(2, p.size)
        org.junit.Assert.assertEquals(300.0, p[0].second, 0.01)
        org.junit.Assert.assertEquals(474.2, p[1].second, 0.01)
        org.junit.Assert.assertEquals("2026-12-08", pk.nisar.solarmaster.core.PvMax.best(p)!!.first)
    }

    @org.junit.Test fun logIsLimited() {
        var log = ""
        for (i in 1..130) log = pk.nisar.solarmaster.core.PvMax.update(log, "d$i", 100.0)
        org.junit.Assert.assertEquals(120, pk.nisar.solarmaster.core.PvMax.parse(log).size)
    }

    @org.junit.Test fun longestGap() {
        val m = 60_000L
        org.junit.Assert.assertNull(pk.nisar.solarmaster.core.CallGaps.longestMinutes(listOf(5L)))
        org.junit.Assert.assertEquals(7L, pk.nisar.solarmaster.core.CallGaps.longestMinutes(listOf(0, m, 8 * m, 9 * m)))
    }
}
