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

    // ---- Checkpoint 2: freshness, completeness, scope and weather adjustment ----
    private val now = 1_800_000_000_000L
    private fun gated(daily: List<DailyUse>, last: Long?, calendar: Long? = 3000, billing: Long? = 3000, billingEnd: LocalDate? = LocalDate.of(2026, 12, 28)) =
        MeterOutlook.evaluate(OutlookInput(today, daily, calendar, billing, billingEnd, 10000, now, last))

    @Test fun staleCounterNeverReassures() {
        val out = gated(steady(300), last = now - MeterOutlook.STALE_MS - 1)
        assertEquals(OutlookRisk.UNKNOWN, out.risk); assertEquals(DataQuality.STALE, out.quality)
        assertTrue(out.reasons.any { it.contains("old") })
    }
    @Test fun missingOrFutureLastReadingIsStale() {
        assertEquals(DataQuality.STALE, gated(steady(300), last = null).quality)
        assertEquals(DataQuality.STALE, gated(steady(300), last = now + 60_000).quality)
    }
    @Test fun freshCounterAllowsOnTrack() {
        val out = gated(steady(300), last = now - 60_000)
        assertEquals(OutlookRisk.ON_TRACK, out.risk); assertEquals(DataQuality.GOOD, out.quality)
    }
    @Test fun staleDataCanStillWarnBecauseUseOnlyGrows() {
        assertEquals(OutlookRisk.CHANGE_SOON, gated(steady(1100), last = now - 2 * MeterOutlook.STALE_MS, calendar = 4000, billing = 4000).risk)
        assertEquals(OutlookRisk.EXCEEDED, gated(steady(300), last = now - 2 * MeterOutlook.STALE_MS, calendar = 17000).risk)
    }
    @Test fun sixDaysMayWarnButNeverReassure() {
        val six = gated(steady(300, 6), last = now - 60_000)
        assertEquals(OutlookRisk.UNKNOWN, six.risk); assertEquals(DataQuality.SPARSE, six.quality)
        assertEquals(OutlookRisk.CHANGE_SOON, gated(steady(1100, 6), last = now - 60_000, calendar = 4000, billing = 4000).risk)
        assertEquals(OutlookRisk.ON_TRACK, gated(steady(300, 7), last = now - 60_000).risk)
    }
    @Test fun scopeSaysWhatWasProjected() {
        assertEquals(OutlookScope.CALENDAR_AND_BILLING, gated(steady(300), now).scope)
        val partial = gated(steady(300), now, billing = null)
        assertEquals(OutlookScope.CALENDAR_ONLY, partial.scope)
        assertTrue(partial.reasons.any { it.contains("billing window") })
        assertEquals(OutlookScope.CALENDAR_ONLY, gated(steady(300), now, billingEnd = null).scope)
        assertEquals(OutlookScope.NONE, MeterOutlook.evaluate(input(steady(300, 3))).scope)
    }

    private val hot = (1..10).map { day(it, 200L + 25 * (10 + 2 * it - 10)) }                // 250..700, rises 25 per degree
    private val histTemps = (1..10).associate { today.minusDays(it.toLong()) to (10.0 + 2 * it) }
    private fun forecastAll(t: Double) = (0..40).associate { today.plusDays(it.toLong()) to t }
    private fun weather(daily: List<DailyUse>, hist: Map<LocalDate, Double>, fc: Map<LocalDate, Double>, calendar: Long = 3000, billing: Long = 3000) =
        MeterOutlook.evaluate(OutlookInput(today, daily, calendar, billing, LocalDate.of(2026, 12, 28), 10000, now, now - 60_000, hist, fc))

    @Test fun hotForecastRaisesTheRiskAndShowsTheAdjustedEnd() {
        assertEquals(OutlookRisk.ON_TRACK, weather(hot, emptyMap(), emptyMap()).risk)         // plain recent average is comfortable
        val out = weather(hot, histTemps, forecastAll(38.0))
        assertEquals(OutlookRisk.CHANGE_SOON, out.risk)
        assertEquals(3000L + 20 * 875, out.adjusted!!.calendarTypicalEnd)                     // capped at 1.25x the highest day seen
        assertEquals(3000L + 16 * 875, out.adjusted!!.billingTypicalEnd)
        assertEquals(25.0, out.adjusted!!.hundredthsPerDegree, 0.001)
        assertTrue(out.reasons.any { it.contains("Forecast temperatures") })
    }
    @Test fun coolForecastNeverRelaxesAWarning() {
        val daily = steady(1100)
        val temps = (1..7).associate { today.minusDays(it.toLong()) to (20.0 + it) }
        val out = weather(daily, temps, forecastAll(5.0), calendar = 4000, billing = 4000)
        assertEquals(OutlookRisk.CHANGE_SOON, out.risk)
    }
    @Test fun weatherAdjustmentNeedsEnoughVariedCorrelatedDays() {
        val few = histTemps.entries.take(7).associate { it.key to it.value }
        assertNull(weather(hot, few, forecastAll(38.0)).adjusted)                             // fewer than 8 days with temperatures
        val flat = histTemps.mapValues { 20.0 + (it.value % 2) }
        assertNull(weather(hot, flat, forecastAll(38.0)).adjusted)                            // under 4 degrees of spread
        val noise = hot.mapIndexed { i, d -> d.copy(hundredths = if (i % 2 == 0) 700L else 250L) }
        val zigzag = histTemps.entries.sortedBy { it.key }.mapIndexed { i, e -> e.key to (10.0 + (i * 7 % 10) * 2) }.toMap()
        assertNull(weather(noise.sortedBy { it.date }, zigzag, forecastAll(38.0)).adjusted)   // weak association is not used
        assertNull(weather(hot, histTemps.mapValues { Double.NaN }, forecastAll(38.0)).adjusted)
    }
    @Test fun forecastBeyondHorizonFallsBackToTypicalDay() {
        val two = mapOf(today to 38.0, today.plusDays(1) to 38.0)
        val out = weather(hot, histTemps, two)
        // Two hot days at the 875 cap, then 18 typical days of 450.
        assertEquals(3000L + 2 * 875 + 18 * 450, out.adjusted!!.calendarTypicalEnd)
    }
}
