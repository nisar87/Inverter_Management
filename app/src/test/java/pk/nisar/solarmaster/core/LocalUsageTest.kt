package pk.nisar.solarmaster.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import pk.nisar.solarmaster.data.DayUsage
import java.time.LocalDate

class LocalUsageTest {
    private fun d(date: String, load: Double, pv: Double) = DayUsage(date, pv, 0.0, 0.0, 0.0, 0.0, load, 0.0, 0.0)

    @Test fun todayYesterdayAndMonth() {
        val days = listOf(d("2026-11-30", 9.0, 1.0), d("2026-12-01", 10.0, 4.0), d("2026-12-17", 12.5, 5.0), d("2026-12-18", 3.5, 2.0))
        val n = LocalUsage.compute(days, LocalDate.of(2026, 12, 18))
        assertEquals(3.5, n.today.loadKwh, 1e-9)
        assertEquals(12.5, n.yesterday.loadKwh, 1e-9)
        assertEquals(26.0, n.month.loadKwh, 1e-9)
        assertEquals(11.0, n.month.solarKwh, 1e-9)
        assertEquals(3, n.month.days)
    }

    @Test fun missingDaysAreNotCounted() {
        val n = LocalUsage.compute(listOf(d("2026-12-01", 10.0, 1.0)), LocalDate.of(2026, 12, 18))
        assertFalse(n.today.hasData)
        assertFalse(n.yesterday.hasData)
        assertTrue(n.month.hasData)
    }

    @Test fun nothingAtAll() {
        val n = LocalUsage.compute(emptyList(), LocalDate.of(2026, 12, 18))
        assertFalse(n.month.hasData)
        assertEquals(0.0, n.month.loadKwh, 0.0)
    }
}
