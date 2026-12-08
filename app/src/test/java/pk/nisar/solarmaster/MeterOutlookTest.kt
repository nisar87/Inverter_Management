package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import java.time.LocalDate

class MeterOutlookTest {
    private val today = LocalDate.of(2026, 12, 12)
    private fun day(back: Int, hundredths: Long) = DailyUse(today.minusDays(back.toLong()), hundredths)
    private fun steady(perDay: Long, n: Int = 7) = (1..n).map { day(it, perDay) }
    private fun input(daily: List<DailyUse>, calendar: Long? = 3000, billing: Long? = 3000,
                      billingEnd: LocalDate? = LocalDate.of(2026, 12, 28), other: Long? = 10000) =
        OutlookInput(today, daily, calendar, billing, billingEnd, other)

    @Test fun tooFewDaysIsUnknownNotExtrapolated() {
        val out = MeterOutlook.evaluate(input(steady(500, 4)))
        assertEquals(OutlookRisk.UNKNOWN, out.risk)
        assertNull(out.typicalDaily); assertNull(out.calendar); assertNull(out.daysToTargetTypical)
    }

    @Test fun exhaustedMeterIsReportedEvenWithoutHistory() {
        val out = MeterOutlook.evaluate(input(emptyList(), calendar = 17000))
        assertEquals(OutlookRisk.EXCEEDED, out.risk)
    }

    @Test fun lowUseStaysOnTrack() {
        val out = MeterOutlook.evaluate(input(steady(300)))
        assertEquals(OutlookRisk.ON_TRACK, out.risk)
        // 20 days from 12 Dec to 1 Jan and 16 to the 28th; today counts fully, which is conservative.
        assertEquals(3000L + 300 * 20, out.calendar!!.typicalEnd)
        assertEquals(3000L + 300 * 16, out.billing!!.typicalEnd)
    }

    @Test fun typicalUsePassingTargetBeforeWindowEndRecommendsChange() {
        val out = MeterOutlook.evaluate(input(steady(1100), calendar = 4000, billing = 4000))
        assertEquals(OutlookRisk.CHANGE_SOON, out.risk)
        assertEquals((17000L - 4000) / 1100, out.daysToTargetTypical!!.toLong())
        assertTrue(out.reasons.any { it.contains("other meter has room") })
    }

    @Test fun onlyHighDaysPassingTargetIsWatchNotChange() {
        // Typical 600/day ends at 150 kWh; the 80th percentile (800/day) ends at 190 kWh: past 170, short of 200.
        val daily = (1..7).map { day(it, if (it <= 2) 800 else 600) }
        val out = MeterOutlook.evaluate(input(daily, calendar = 3000, billing = 3000))
        assertEquals(600L, out.typicalDaily)
        assertEquals(OutlookRisk.WATCH, out.risk)
    }

    @Test fun ceilingRiskTriggersChangeEvenWhenTargetNotPassedTypically() {
        // Typical 500/day keeps below 170 but the high percentile would pass 200 kWh over the window.
        val daily = (1..10).map { day(it, if (it <= 3) 2500 else 500) }
        val out = MeterOutlook.evaluate(input(daily, calendar = 5000, billing = 5000))
        assertEquals(OutlookRisk.CHANGE_SOON, out.risk)
    }

    @Test fun tightOtherMeterIsStatedHonestly() {
        val out = MeterOutlook.evaluate(input(steady(1100), calendar = 4000, billing = 4000, other = 1000))
        assertTrue(out.reasons.any { it.contains("both meters are tight") })
        val unknown = MeterOutlook.evaluate(input(steady(1100), calendar = 4000, billing = 4000, other = null))
        assertTrue(unknown.reasons.any { it.contains("not known") })
    }

    @Test fun billingWindowWithoutReadingDateIsNotProjected() {
        val out = MeterOutlook.evaluate(input(steady(300), billingEnd = null))
        assertNull(out.billing)
        assertNotNull(out.calendar)
        assertTrue(out.reasons.any { it.contains("reading date is unknown") })
    }

    @Test fun expiredBillingWindowIsNotProjected() {
        val out = MeterOutlook.evaluate(input(steady(300), billingEnd = today.minusDays(1)))
        assertNull(out.billing)
    }

    @Test fun todayAndFutureDaysAreNotUsedAsHistory() {
        val daily = steady(300) + listOf(DailyUse(today, 99999), DailyUse(today.plusDays(1), 99999))
        assertEquals(300L, MeterOutlook.evaluate(input(daily)).typicalDaily)
    }

    private fun obs(date: LocalDate, minuteOfDay: Int, raw: Long) =
        CounterObservation(MeterAccounting.startOf(date) + minuteOfDay * 60_000L, raw, 0, 1)

    @Test fun dailyUseFromCounterAcrossMidnightStepIsInterpolated() {
        val d = LocalDate.of(2026, 12, 11)
        val readings = listOf(obs(d, 0, 1000), obs(d, 600, 1300), obs(d, 1200, 1700),
            obs(d, 1439, 1795), obs(d.plusDays(1), 1, 1805))
        val use = MeterOutlook.dailyUse(readings, d.plusDays(1))
        // Midnight falls inside the 1439 -> 1441 step: 1795 + 10 * (1/2) = 1800, so 8.00 kWh.
        assertEquals(listOf(DailyUse(d, 800)), use)
    }

    @Test fun dailyUseRejectsCounterResetAndLargeBoundaryGaps() {
        val d = LocalDate.of(2026, 12, 11)
        val reset = listOf(obs(d, 0, 1000), obs(d, 600, 1300), obs(d, 700, 50), obs(d.plusDays(1), 0, 400))
        assertTrue(MeterOutlook.dailyUse(reset, d.plusDays(1)).isEmpty())
        val sparse = listOf(obs(d, 0, 1000), obs(d.plusDays(1), 0, 1800))
        assertEquals(listOf(DailyUse(d, 800)), MeterOutlook.dailyUse(sparse, d.plusDays(1)))
        val farBoundary = listOf(obs(d, 120, 1000), obs(d.plusDays(1), 120, 1800))
        assertTrue(MeterOutlook.dailyUse(farBoundary, d.plusDays(1)).isEmpty())
    }

    @Test fun dailyUseIgnoresTodayAndMissingDays() {
        val d = LocalDate.of(2026, 12, 11)
        val readings = listOf(obs(d, 0, 1000), obs(d.plusDays(1), 0, 1500), obs(d.plusDays(1), 600, 1600))
        val use = MeterOutlook.dailyUse(readings, d.plusDays(1), days = 5)
        assertEquals(1, use.size)
        assertEquals(500L, use.single().hundredths)
    }
}
