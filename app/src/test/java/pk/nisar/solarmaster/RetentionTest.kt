package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.Retention
import java.time.LocalDate

/** LAI-07: raw data is pruned only after summaries, archive verification and with no open episode; partial days stay null. */
class RetentionTest {
    private val today = LocalDate.of(2026, 12, 10)
    private val cutoff = today.minusDays(Retention.RAW_DAYS)

    @Test fun nothingYoungerThanThreeYearsIsEverEligible() {
        assertEquals(Retention.Hold.NOTHING_OLD, Retention.plan(today, cutoff, { true }, false, null, 0).hold)
        assertEquals(Retention.Hold.NOTHING_OLD, Retention.plan(today, null, { true }, false, null, 0).hold)
    }

    @Test fun summariesComeFirstThenTheArchiveThenOpenEpisodes() {
        val oldest = cutoff.minusDays(3)
        val p = Retention.plan(today, oldest, { it != cutoff.minusDays(2) }, false, null, 0)
        assertEquals(Retention.Hold.SUMMARIES_MISSING, p.hold); assertEquals(listOf(cutoff.minusDays(2)), p.summariseDates)
        assertEquals(Retention.Hold.ARCHIVE_NOT_VERIFIED, Retention.plan(today, oldest, { true }, true, cutoff.minusDays(5), 0).hold)
        assertEquals(Retention.Hold.OPEN_EPISODES, Retention.plan(today, oldest, { true }, true, cutoff, 1).hold)
        assertEquals(Retention.Hold.NONE, Retention.plan(today, oldest, { true }, true, cutoff, 0).hold)
        assertEquals(Retention.Hold.NONE, Retention.plan(today, oldest, { true }, false, null, 0).hold)
    }

    @Test fun aPartialDaySummaryKeepsItsExtremesButNoEnergy() {
        val m = Retention.Minute(1200.0, 600.0, 2.0, 0.0, 25.0, 80.0)
        val full = Retention.summarise(List(1440) { m })
        assertEquals(1200.0 * 1440 / 60_000.0, full["pvKwh"]!!, 1e-9); assertEquals(48.0, full["chargeAh"]!!, 1e-9)
        val partial = Retention.summarise(List(600) { m })
        assertNull(partial["pvKwh"]); assertNull(partial["loadKwh"]); assertEquals(25.0, partial["battMinV"]!!, 0.0)
    }
}
