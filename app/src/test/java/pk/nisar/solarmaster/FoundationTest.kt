package pk.nisar.solarmaster

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.Fault
import java.time.LocalDate

/** Regression tests for the baseline audit (spec section 4). Each one failed on v1.0.37. */
class FoundationTest {
    @Test fun vendorFaultDatesAreReadAsDates() {
        assertEquals(LocalDate.of(2025, 4, 15), FaultDate.parse("15 April 2025"))
        assertEquals(LocalDate.of(2025, 4, 5), FaultDate.parse("5 Apr 2025"))
        assertEquals(LocalDate.of(2026, 12, 8), FaultDate.parse("2026-12-08"))
        assertNull(FaultDate.parse("not a date"))
    }

    @Test fun faultWindowIsNotACompareOfText() {
        // As text, "9 December 2026" >= "2026-12-01" is false ('9' < '2' fails) and "15 ..." sorts before ISO dates.
        val f = Fault("9 December 2026", "10:00", "10:05", "Battery low (04)")
        assertTrue(FaultDate.inRange(f, LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 20)))
        assertFalse(FaultDate.inRange(f, LocalDate.of(2026, 12, 10), LocalDate.of(2026, 12, 20)))
        assertFalse(FaultDate.inRange(Fault("garbage", "", "", "x"), LocalDate.MIN, LocalDate.MAX))
    }

    @Test fun faultLogKeepsNewestByRealDate() {
        val a = Fault("9 December 2026", "1", "2", "Battery low (04)")
        val b = Fault("15 April 2025", "1", "2", "Battery low (04)")
        val log = FaultLog.merge("", listOf(b, a))
        assertEquals("9 December 2026", FaultLog.parse(log).first().date)
    }

    @Test fun malformedProtectiveSettingValuesAreRejected() {
        val p = SystemProfile()
        for (value in listOf("-10", "invalid", "10abc", "NaN", "Infinity", "1e2", "")) {
            assertFalse(value, Tuner.withinProfile("ac_charging_current", value, p))
            assertFalse(value, Tuner.withinProfile("max_charging_current", value, p))
            assertFalse(value, Tuner.withinProfile("battery_cut-off_volt", value, p))
        }
        assertTrue(Tuner.withinProfile("ac_charging_current", "2 A", p))
    }

    @Test fun chargingCurrentMustRespectBothLimits() {
        val p = SystemProfile()                       // ceiling 20% of capacity, maker limit from the profile
        val ceiling = p.chargeCeilingA
        assertFalse(Tuner.withinProfile("ac_charging_current", (ceiling + 5).toString(), p))
        assertFalse(Tuner.withinProfile("ac_charging_current", (p.maxChgA + 5).toString(), p))
        assertTrue(Tuner.withinProfile("ac_charging_current", "2", p))
        assertFalse(Tuner.withinProfile("max_charging_current", (p.maxChgA + 1).toString(), p))
    }
}
