package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.AiEvidence
import pk.nisar.solarmaster.data.DayUsage
import java.time.LocalDate
import java.time.YearMonth

class AiEvidenceTest {
    private fun day(d: LocalDate, pv: Double = 10.0) = DayUsage(d.toString(), pv, 2.0, 1.0, 3.0, 2.0, 8.0, 3000.0, 2500.0)
    private val monday = LocalDate.of(2026, 12, 7)

    @Test fun dailyUsesOnlyAllowlistedNumbers() {
        val e = AiEvidence.daily(day(monday))!!
        assertTrue(e.keys.all { it in AiEvidence.RANGES || it in AiEvidence.FLAGS })
        assertEquals(10.0, e["pvKwh"]); assertEquals(8.0, e["loadKwh"]); assertEquals(3.0, e["gridKwh"]); assertEquals(2500.0, e["peakDemandW"])
    }

    @Test fun incompleteWeekIsNotReported() {
        val six = (0L..5L).map { day(monday.plusDays(it)) }
        assertNull(AiEvidence.weekly(six, monday))
        assertNotNull(AiEvidence.weekly(six + day(monday.plusDays(6)), monday))
    }

    @Test fun weekMustStartOnMondayAndDuplicatesDoNotCount() {
        val full = (0L..6L).map { day(monday.plusDays(it)) }
        assertNull(AiEvidence.weekly(full, monday.plusDays(1)))
        assertNull(AiEvidence.weekly(full.drop(1) + day(monday.plusDays(1)), monday))
    }

    @Test fun weeklySumsAndScalesRanges() {
        val e = AiEvidence.weekly((0L..6L).map { day(monday.plusDays(it), pv = 100.0) }, monday)!!
        assertEquals(700.0, e["pvKwh"])   // above the 200/day single-day cap, within 7 days
        assertNull(AiEvidence.daily(day(monday, pv = 700.0))?.get("pvKwh"))
    }

    @Test fun monthlyNeedsEveryDay() {
        val m = YearMonth.of(2026, 11)
        val all = (1..30).map { day(m.atDay(it)) }
        assertNotNull(AiEvidence.monthly(all, m)); assertNull(AiEvidence.monthly(all.drop(1), m))
    }

    @Test fun nonFiniteAndOutOfRangeValuesAreDropped() {
        val c = AiEvidence.Context(meterRemainingKwh = Double.NaN, batteryMinVolts = 999.0, reserveLowPct = 40.0)
        val e = AiEvidence.daily(day(monday), c)!!
        assertFalse("meterRemainingKwh" in e); assertFalse("batteryMinVolts" in e); assertEquals(40.0, e["batteryReservePctLow"])
    }

    @Test fun latestPeriodsAreCompleteOnes() {
        val p = AiEvidence.latestPeriods(LocalDate.of(2026, 12, 9)).associate { it.kind to it.period }
        assertEquals("2026-12-08", p["daily"]); assertEquals("2026-11-30", p["weekly"]); assertEquals("2026-11", p["monthly"])
    }

    @Test fun badRequestReturnsNull() { assertNull(AiEvidence.forRequest(pk.nisar.solarmaster.core.ReportRequest("weekly", "garbage"), emptyList())) }
}
