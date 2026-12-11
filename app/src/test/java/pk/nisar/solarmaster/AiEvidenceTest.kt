package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.AiEvidence
import pk.nisar.solarmaster.core.DailyUse
import pk.nisar.solarmaster.core.ReportRequest
import pk.nisar.solarmaster.data.DayUsage
import java.time.LocalDate
import java.time.YearMonth

class AiEvidenceTest {
    private fun day(d: LocalDate, pv: Double = 10.0, load: Double = 8.0) = DayUsage(d.toString(), pv, 2.0, 1.0, 3.0, 2.0, load, 3000.0, 2500.0)
    private val empty = { d: LocalDate -> DayUsage(d.toString(), 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0) }
    private val monday = LocalDate.of(2026, 12, 7)
    private val today = LocalDate.of(2026, 12, 9)

    @Test fun dailyUsesOnlyAllowlistedNumbersAndStatesCoverage() {
        val e = AiEvidence.daily(monday, listOf(day(monday)))!!
        assertTrue(e.keys.all { it in AiEvidence.RANGES || it in AiEvidence.FLAGS })
        assertEquals(10.0, e["pvKwh"]); assertEquals(8.0, e["inverterLoadKwh"]); assertEquals(3.0, e["inverterGridKwh"]); assertEquals(100.0, e["dataCoveragePct"])
        assertFalse("ambiguous names are gone", e.containsKey("loadKwh") || e.containsKey("gridKwh"))
    }

    @Test fun anEmptyOrBrokenDayRecordIsNotAMeasuredDayAndNeverBecomesZero() {
        assertNull(AiEvidence.daily(monday, listOf(empty(monday))))
        assertNull(AiEvidence.daily(monday, listOf(day(monday).copy(pv = Double.NaN))))
        assertNull(AiEvidence.daily(monday, listOf(day(monday).copy(outLoad = -1.0))))
        assertNull(AiEvidence.daily(monday, emptyList()))
    }

    @Test fun weekAllowsAFewMissingDaysButSumsOnlyMeasuredOnesAndSaysSo() {
        val six = (0L..5L).map { day(monday.plusDays(it)) } + empty(monday.plusDays(6))
        val e = AiEvidence.weekly(monday, six)!!
        assertEquals(60.0, e["pvKwh"]); assertEquals(85.0, e["dataCoveragePct"])
        assertNull("four of seven is below the minimum", AiEvidence.weekly(monday, (0L..3L).map { day(monday.plusDays(it)) }))
    }

    @Test fun weekMustStartOnMondayAndDuplicateDaysDoNotCount() {
        val full = (0L..6L).map { day(monday.plusDays(it)) }
        assertNull(AiEvidence.weekly(monday.plusDays(1), full))
        val dup = (0L..5L).map { day(monday.plusDays(it)) } + day(monday)
        assertNull("a duplicated date is ambiguous and not counted, leaving too few measured days",
            AiEvidence.weekly(monday, dup.take(3) + dup.last()))
        assertNull("a date present twice is ambiguous, not measured", AiEvidence.daily(monday, listOf(day(monday), day(monday, pv = 99.0))))
    }

    @Test fun weeklyAccumulatedFiguresScaleTheirRange() {
        val e = AiEvidence.weekly(monday, (0L..6L).map { day(monday.plusDays(it), pv = 100.0) })!!
        assertEquals(700.0, e["pvKwh"])
        assertNull(AiEvidence.daily(monday, listOf(day(monday, pv = 700.0)))?.get("pvKwh"))
    }

    @Test fun wholeHouseImportComesOnlyFromTheTuyaLedgerAndOnlyWhenEveryDayHasIt() {
        val days = listOf(day(monday)); val ledger = listOf(DailyUse(monday, 1234))
        val e = AiEvidence.daily(monday, days, AiEvidence.Context(wholeHouse = ledger))!!
        assertEquals(12.34, e["wholeHouseImportKwh"]); assertEquals(3.0, e["inverterGridKwh"])      // reported separately, never summed
        assertFalse(AiEvidence.daily(monday, days)!!.containsKey("wholeHouseImportKwh"))
        val week = (0L..6L).map { day(monday.plusDays(it)) }
        val partial = (0L..5L).map { DailyUse(monday.plusDays(it), 1000) }
        assertFalse("a partial ledger would understate the total", AiEvidence.weekly(monday, week, AiEvidence.Context(wholeHouse = partial))!!.containsKey("wholeHouseImportKwh"))
        assertEquals(70.0, AiEvidence.weekly(monday, week, AiEvidence.Context(wholeHouse = partial + DailyUse(monday.plusDays(6), 1000)))!!["wholeHouseImportKwh"])
    }

    @Test fun contradictoryRangesAreDroppedNotSent() {
        val c = AiEvidence.Context(reserveLowPct = 80.0, reserveHighPct = 40.0, forecastTomorrowKwh = 30.0, forecastLowKwh = 10.0, forecastHighKwh = 20.0)
        val e = AiEvidence.daily(monday, listOf(day(monday)), c)!!
        assertFalse(e.keys.any { it.startsWith("batteryReservePct") || it.startsWith("forecastKwh") })
        val good = AiEvidence.daily(monday, listOf(day(monday)), AiEvidence.Context(reserveLowPct = 40.0, reserveHighPct = 60.0, forecastTomorrowKwh = 15.0, forecastLowKwh = 10.0, forecastHighKwh = 20.0))!!
        assertEquals(40.0, good["batteryReservePctLow"]); assertEquals(15.0, good["forecastKwhTomorrow"])
    }

    @Test fun nonFiniteAndOutOfRangeContextIsDropped() {
        val e = AiEvidence.daily(monday, listOf(day(monday)), AiEvidence.Context(meterRemainingKwh = Double.NaN, batteryMinVolts = 999.0))!!
        assertFalse("meterRemainingKwh" in e); assertFalse("batteryMinVolts" in e)
    }

    @Test fun monthlyNeedsMostDaysAndAPeriodThatHasEnded() {
        val m = YearMonth.of(2026, 11); val all = (1..30).map { day(m.atDay(it)) }
        assertNotNull(AiEvidence.monthly(m, all)); assertNull(AiEvidence.monthly(m, all.take(20)))
        assertNotNull(AiEvidence.forRequest(ReportRequest("monthly", "2026-11"), all, today))
        val dec = YearMonth.of(2026, 12); assertNull(AiEvidence.forRequest(ReportRequest("monthly", "2026-12"), (1..8).map { day(dec.atDay(it)) }, today))
    }

    @Test fun periodsThatHaveNotEndedAreNeverRequested() {
        val d = (0L..8L).map { day(LocalDate.of(2026, 12, 1).plusDays(it)) }
        assertNull(AiEvidence.forRequest(ReportRequest("daily", "2026-12-09"), d, today))              // today is still in progress
        assertNotNull(AiEvidence.forRequest(ReportRequest("daily", "2026-12-08"), d, today))
        assertNull(AiEvidence.forRequest(ReportRequest("weekly", "2026-12-07"), d, today))             // week ends 13 December
        assertNotNull(AiEvidence.forRequest(ReportRequest("weekly", "2026-11-30"), (0L..6L).map { day(LocalDate.of(2026, 11, 30).plusDays(it)) }, today))
    }

    @Test fun latestPeriodsAreEndedOnes() {
        val p = AiEvidence.latestPeriods(today).associate { it.kind to it.period }
        assertEquals("2026-12-08", p["daily"]); assertEquals("2026-11-30", p["weekly"]); assertEquals("2026-11", p["monthly"])
        AiEvidence.latestPeriods(today).forEach { assertTrue(AiEvidence.ended(it, today)) }
    }

    @Test fun badRequestReturnsNull() { assertNull(AiEvidence.forRequest(ReportRequest("weekly", "garbage"), emptyList(), today)) }
}
