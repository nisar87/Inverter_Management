package pk.nisar.solarmaster

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.ProviderBudget
import pk.nisar.solarmaster.data.SolarApi

/** AUD-07, GAP-11, GAP-12: missing provider values are unknown, never zero; the provider budget survives clock changes. */
class ProviderDataQualityTest {
    @Test fun strictNumbersAcceptOnlyRealNumbers() {
        assertEquals(12.5, SolarApi.numOrNull("12.5")!!, 0.0)
        assertEquals(12.5, SolarApi.numOrNull(" 12.5 kWh ")!!, 0.0)
        assertEquals(-3.0, SolarApi.numOrNull("-3")!!, 0.0)
        assertEquals(0.0, SolarApi.numOrNull("0")!!, 0.0)
        for (bad in listOf(null, "", "  ", "null", "NULL", "--", "n/a", "12.5.3", "1e5", "abc12", "12 34", "NaN", "Infinity"))
            assertNull("'$bad' is not a measurement", SolarApi.numOrNull(bad))
    }

    private fun dayJson(vararg drop: String): JSONObject {
        val o = JSONObject().put("Date", "2026-12-09")
        listOf("PV_Watt" to "11.2", "PV_Batt_Charge" to "3.1", "Grid_Batt_Charge" to "0", "Battery_Load" to "2.4",
            "Grid_Load" to "4.0", "Output_Load" to "9.9", "Peak_PV" to "2900", "Peak_Load" to "3100")
            .forEach { (k, v) -> if (k !in drop) o.put(k, v) }
        return o
    }

    @Test fun aCompleteDayIsKeptExactly() {
        val d = SolarApi.day(dayJson(), "2026-12-09", "")!!
        assertEquals(11.2, d.pv, 0.0); assertEquals(0.0, d.gridBatt, 0.0); assertEquals(3100.0, d.peakLoad, 0.0)
    }

    @Test fun aDayWithAnyMissingOrInvalidFigureIsNotStoredAsZeros() {
        for (k in listOf("PV_Watt", "Grid_Load", "Peak_Load")) assertNull(k, SolarApi.day(dayJson(k), "2026-12-09", ""))
        assertNull(SolarApi.day(dayJson().put("Grid_Load", JSONObject.NULL), "2026-12-09", ""))
        assertNull(SolarApi.day(dayJson().put("Grid_Load", "—"), "2026-12-09", ""))
        assertNull("a negative energy total is not a measurement", SolarApi.day(dayJson().put("Grid_Load", "-1"), "2026-12-09", ""))
    }

    @Test fun aRangeKeepsCompleteDaysAndReportsTheIncompleteOnes() {
        val a = org.json.JSONArray().put(dayJson()).put(dayJson("Output_Load").put("Date", "2026-12-10"))
        val days = SolarApi.dayList(JSONObject().put("Day_Data", a))
        assertEquals(listOf("2026-12-09"), days.map { it.date })
        assertEquals(listOf("2026-12-10"), SolarApi.incompleteDays)
    }

    // --- Provider budget ---

    @Test fun retryAfterIsBoundedAndAMissingHeaderMeansTheFullPause() {
        val now = 1_800_000_000_000L
        assertEquals(120_000L, ProviderBudget.retryAfterMs("120", now))
        assertEquals("never shorter than a minute", 60_000L, ProviderBudget.retryAfterMs("1", now))
        assertEquals("never longer than the documented hour plus margin", ProviderBudget.MAX_PAUSE_MS, ProviderBudget.retryAfterMs("86400", now))
        assertEquals(ProviderBudget.MAX_PAUSE_MS, ProviderBudget.retryAfterMs(null, now))
        assertEquals(ProviderBudget.MAX_PAUSE_MS, ProviderBudget.retryAfterMs("soon", now))
        val date = java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME.format(java.time.Instant.ofEpochMilli(now + 300_000).atZone(java.time.ZoneOffset.UTC))
        assertEquals(300_000.0, ProviderBudget.retryAfterMs(date, now).toDouble(), 1_000.0)
    }

    @Test fun aPauseCannotBeShortenedByAWallClockJumpAndSurvivesAReboot() {
        val p = ProviderBudget.pause(1_800_000_000_000L, 50_000, 3_600_000)
        assertTrue(p.active(1_800_000_000_000L + 60_000, 110_000))
        assertTrue("wall clock jumped forward two hours, monotonic says 1 minute", p.active(1_800_000_000_000L + 7_200_000, 110_000))
        assertTrue("after a reboot the monotonic clock restarted; the wall deadline still holds", p.active(1_800_000_000_000L + 600_000, 5_000))
        assertFalse(p.active(1_800_000_000_000L + 3_700_000, 50_000 + 3_700_000))
        assertTrue(p.remainingMs(1_800_000_000_000L + 7_200_000, 110_000) in 3_400_000..3_600_000)
    }

    @Test fun theRequestWindowRunsOnTheMonotonicClockAndRestoresConservatively() {
        assertEquals(listOf(10_000L, 50_000L), ProviderBudget.live(listOf(0L, 10_000L, 50_000L), 69_000))
        val wallNow = 1_800_000_000_000L
        val restored = ProviderBudget.restore(listOf(wallNow - 90_000, wallNow - 30_000, wallNow + 600_000), wallNow, 5_000)
        assertEquals("old stamps drop; a future stamp (clock rolled back) counts as just now", listOf(5_000L - 30_000, 5_000L), restored)
    }
}
