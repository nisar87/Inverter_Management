package pk.nisar.solarmaster

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import java.time.LocalDate

class MeterAccountingTest {
    private val day = LocalDate.of(2026, 12, 10)
    private val now = MeterAccounting.startOf(day)
    private fun obs(min: Long, raw: Long, meter: Int = 0, generation: Long = 1) =
        CounterObservation(now + min * 60_000, raw, meter, generation)
    private fun anchor(used: Long, date: LocalDate = day.withDayOfMonth(1)) = UsageAnchor(now, date, used)
    private fun allowance(m: Int, r: List<CounterObservation>, p: UsageAnchor?, b: UsageAnchor?) =
        MeterAccounting.allowance(m, r, p, b, r.last().atMs)

    @Test fun twoIndependentAllowancesAndNoPumpEstimate() {
        val readings = listOf(obs(0, 100000), obs(1, 100100), obs(2, 100100, 1, 2),
            obs(3, 100200, 1, 2), obs(4, 100200, 0, 3), obs(5, 100300, 0, 3))
        assertEquals(16800L, allowance(0, readings, anchor(0), anchor(0)).remaining)
        assertEquals(12900L, allowance(1, readings, anchor(4000), anchor(4000)).remaining)
    }

    @Test fun generationChangeEvenIfSameMeterMakesDeltaUnassigned() {
        val r = listOf(obs(0, 900), obs(1, 1000, 0, 4))
        val a = allowance(0, r, anchor(4000), anchor(0))
        val b = allowance(1, r, anchor(4000), anchor(0))
        assertEquals(12900L, a.remaining); assertEquals(12900L, b.remaining)
        assertEquals(100L, a.calendar!!.uncertain)
    }

    @Test fun resetUnknownAndRequiresPhysicalReconciliation() {
        val r = listOf(obs(0, 10000), obs(1, 1), obs(2, 4))
        assertNull(allowance(0, r, anchor(0), anchor(0)).remaining)
        val corrected = UsageAnchor(now + 60_000, day.withDayOfMonth(1), 4000)
        assertEquals(12997L, allowance(0, r, corrected, corrected).remaining)
    }

    @Test fun missingAndOldAnchorNeverBecomeZero() {
        assertNull(allowance(0, listOf(obs(1, 900)), anchor(0), anchor(0)).remaining)
        assertNull(allowance(0, listOf(obs(-10, 900), obs(1, 910)), anchor(0), anchor(0)).remaining)
        assertNull(allowance(0, listOf(obs(0, 900)), null, anchor(0)).remaining)
        assertFalse(MeterAccounting.isRecent(now, now+180001))
        assertFalse(MeterAccounting.isRecent(now+1, now))
    }

    @Test fun calendarRenewsWithoutResettingBilling() {
        val start = MeterAccounting.startOf(day.withDayOfMonth(1).plusMonths(1))
        val r = listOf(obs(0, 1000), CounterObservation(start-60_000, 1100, 0, 1), CounterObservation(start+60_000, 1200, 0, 1))
        val a = allowance(0, r, anchor(1000), anchor(16000, day))
        assertEquals(100L, a.calendar!!.upper)
        assertEquals(800L, a.remaining)
        assertEquals(0L, a.calendar.assigned)
    }

    @Test fun billReadingDoesNotResetCalendar() {
        val r = listOf(obs(0, 1000), obs(1, 1100), obs(2, 1200))
        val b = UsageAnchor(now+60_000, day, 0)
        val a = allowance(0, r, anchor(5000), b)
        assertEquals(5200L, a.calendar!!.assigned)
        assertEquals(100L, a.billing!!.assigned)
        assertEquals(11800L, a.remaining)
    }

    @Test fun aConservativeCalendarAnchorIsNotMeasuredUsage() {
        val r = listOf(obs(0, 1000), obs(1, 1100))
        val a = allowance(0, r, anchor(0).copy(uncertain = 4000), anchor(4000))
        assertEquals(100L, a.calendar!!.assigned)
        assertEquals(4000L, a.calendar.uncertain)
        assertEquals(12900L, a.remaining)
    }

    @Test fun theBillingWindowEndsAtTheNextReadingDate() {
        val periodStart = day.withDayOfMonth(1)
        val nextReading = MeterAccounting.startOf(periodStart.plusMonths(1))
        val r = listOf(CounterObservation(nextReading - 4 * 86_400_000L, 4900, 0, 1), CounterObservation(nextReading - 60_000, 5000, 0, 1), CounterObservation(nextReading + 60_000, 5100, 0, 1),
            CounterObservation(nextReading + 120_000, 5300, 0, 1))
        val bill = UsageAnchor(nextReading - 3_000_000, periodStart, 15000)       // the old cycle had used 150.00 kWh
        val a = MeterAccounting.allowance(0, r, anchor(0), bill, nextReading + 150_000)
        assertEquals(periodStart.plusMonths(1), a.billStart)
        assertEquals(0L, a.billing!!.assigned)                                     // the days around the estimated date are uncertain, not zero (audit S-3)
        assertEquals(400L, a.billing!!.uncertain)
    }
}
