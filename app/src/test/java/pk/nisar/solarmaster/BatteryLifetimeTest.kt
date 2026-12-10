package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*

/** LAI-06: measured backup per bank, compared like with like; a decline makes planning cautious; no invented health figures. */
class BatteryLifetimeTest {
    private val e = "b".repeat(32)
    /** A 24 V flooded bank discharging 20 A; voltage falls 0.01 V per minute from 25.4 V. */
    private fun night(from: Long, fall: Double = 0.01, minutes: Int = 600) = (0 until minutes).map { i ->
        NightMinute(from + i, 25.4 - i * fall, 20.0, 0.0, if (i == 300) 900.0 else 600.0) }

    @Test fun ampHoursToTheLowVoltagePointAreMeasured() {
        val n = BatteryLifetime.observe(night(1_000), 1_000, 1_600, e, "Tubular flooded", 24.0, "winter")!!
        // knee for 24 V flooded = 23.6 V, reached after 180 minutes at 20 A = 60 Ah
        assertEquals(180, n.minutesToKnee); assertEquals(60.33, n.ahToKnee!!, 0.1)
        assertEquals("500-800", n.loadBand); assertTrue(n.lowVoltMinutes > 0)
        assertNull("under 90 % coverage is not an observation", BatteryLifetime.observe(night(1_000, minutes = 400), 1_000, 1_600, e, "Tubular flooded", 24.0, "winter"))
        assertEquals("lithium uses its own low-voltage point", 12.6, BatteryLifetime.kneePerBlock("LiFePO4"), 0.0)
    }

    @Test fun aDecliningBankIsRecognisedAndOnlyEverMakesPlanningMoreCautious() {
        val early = (0 until 10).map { BatteryLifetime.observe(night(it * 2_000L), it * 2_000L, it * 2_000L + 600, e, "flooded", 24.0, "winter")!! }
        val late = (10 until 20).map { BatteryLifetime.observe(night(it * 2_000L, fall = 0.014), it * 2_000L, it * 2_000L + 600, e, "flooded", 24.0, "winter")!! }
        val r = BatteryLifetime.trend(early + late, e, "500-800")
        assertEquals(BackupTrend.DECLINING, r.trend); assertTrue(r.planningFactor < 1.0 && r.planningFactor >= 0.6)
        assertEquals(BackupTrend.STEADY, BatteryLifetime.trend(early + early.map { it.copy(startMinute = it.startMinute + 100_000) }, e, "500-800").trend)
        assertEquals(1.0, BatteryLifetime.trend(early, e, "500-800").planningFactor, 0.0)
        assertEquals("another bank's nights are not compared", BackupTrend.NOT_ENOUGH_EVIDENCE, BatteryLifetime.trend(early + late, "c".repeat(32), "500-800").trend)
    }
}
