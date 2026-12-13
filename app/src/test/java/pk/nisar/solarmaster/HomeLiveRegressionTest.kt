package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.Status

/**
 * Regression for the 1.0.515 bug: readings arrive from the server every 5 s while the Home clock only ticked every 15 s, so each
 * new reading looked newer than "now", was judged stale, and the numbers vanished after a second.
 */
class HomeLiveRegressionTest {
    private val zone = MeterAccounting.zone
    private val t0 = VendorObservation.timestampMs("12:00 9-Dec-26", zone)!!
    private fun at(ms: Long): String = java.time.Instant.ofEpochMilli(ms).atZone(zone).let { "%02d:%02d %d-Dec-26".format(it.hour, it.minute, it.dayOfMonth) }
    private fun reading(fetchedAt: Long) = Status(acVolt = 230.0, acFreq = 50.0, acWatt = 400.0, acAmp = 2.0, outVolt = 230.0, outFreq = 50.0,
        pvVolt = 300.0, pvWatt = 1800.0, pvAmp = 6.0, pvEff = 0.0, temp1 = 40.0, temp2 = 42.0, fan = 0.0,
        loadW = 900.0, loadVA = 950.0, loadPct = 28.0, loadA = 4.0, battVolt = 24.0, battPct = 80.0,
        chgA = 12.0, chgW = 288.0, disA = 0.0, disW = 0.0, mode = "Battery", error = "", chargeMode = "Solar first",
        lastUpdate = at(fetchedAt), updateAgeMin = 0, fetchedAt = fetchedAt,
        observedPvW = 1800.0, observedLoadW = 900.0, observedAcW = 400.0, observedBattV = 24.0,
        observedChargeA = 12.0, observedDischargeA = 0.0, observedSoc = 80.0, observedTempsC = listOf(40.0, 42.0))

    /** Ten minutes: a poll every 5 s, a UI clock tick every 15 s. Every frame the owner could see must show live numbers. */
    @Test fun readingsEveryFiveSecondsWithASlowClockStayLive() {
        var uiClock = t0; var latest: Status? = null
        var frames = 0
        for (sec in 0..600) {
            val wall = t0 + sec * 1000L
            if (sec % 5 == 0) latest = reading(wall)
            if (sec % 15 == 0) uiClock = wall                        // the slow tick
            val q = HomePowerEvidence.fromStatus(latest, HomePowerEvidence.judgedAt(uiClock, latest), zone).quality
            assertEquals("second $sec", HomeReadingQuality.LIVE, q); frames++
        }
        assertEquals(601, frames)
    }

    @Test fun theOldRuleWouldHaveDroppedTheReadingBetweenTicks() {
        val wall = t0 + 20_000L                       // a poll landed 5 s after the last 15 s clock tick
        val s = reading(wall); val staleClock = t0 + 15_000L
        assertEquals("the bug: judged against the stale clock", HomeReadingQuality.STALE, HomePowerEvidence.fromStatus(s, staleClock, zone).quality)
        assertEquals(HomeReadingQuality.LIVE, HomePowerEvidence.fromStatus(s, HomePowerEvidence.judgedAt(staleClock, s), zone).quality)
    }

    @Test fun theFixDoesNotMakeOldReadingsLive() {
        val s = reading(t0)
        val later = t0 + 4 * 60_000L                  // four minutes later with no new reading
        assertEquals(HomeReadingQuality.STALE, HomePowerEvidence.fromStatus(s, HomePowerEvidence.judgedAt(later, s), zone).quality)
        assertEquals(HomeReadingQuality.UNAVAILABLE, HomePowerEvidence.fromStatus(null, HomePowerEvidence.judgedAt(later, null), zone).quality)
    }
}
