package pk.nisar.solarmaster.core.finance

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate

/** GAP-08: outside a verified schedule the owner is told so; nothing is guessed. */
class TariffRenewalTest {
    @Test fun aPeriodWithoutAVerifiedScheduleSaysSoAndNamesTheLastVerifiedDay() {
        val last = TariffRenewal.lastVerifiedDay()!!
        assertNull(TariffRenewal.message(last))
        val m = TariffRenewal.message(last.plusDays(1))!!
        assertTrue(m.contains("not yet verified")); assertTrue(m.contains(last.toString()))
        assertTrue(TariffRenewal.covered(LocalDate.of(2026, 6, 1)))
        assertFalse(TariffRenewal.covered(LocalDate.of(2027, 1, 1)))
    }
}
