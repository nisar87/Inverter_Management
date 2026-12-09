package pk.nisar.solarmaster.finance

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.finance.*
import java.time.LocalDate

class DomesticTariffEngineTest {
    private val window = BillingWindow(LocalDate.of(2026, 10, 28), LocalDate.of(2026, 11, 28), true)
    private val supply = ResidentialSupply(true, 150L, true)

    private fun scenario(units: Long, category: DomesticClass, connection: ResidentialSupply = supply,
                         period: BillingWindow = window, catalog: TariffCatalog = IescoTariff2026.catalog) =
        DomesticTariffEngine.scenario(TariffScenario(period, connection, category, units), catalog)

    private fun cost(units: Long, category: DomesticClass, connection: ResidentialSupply = supply) =
        (scenario(units, category, connection) as TariffScenarioResult.Available).scenario

    private fun reason(result: TariffScenarioResult) = (result as TariffScenarioResult.Unavailable).reason

    @Test fun protectedPreviousSlabAndOperationalTargetBoundaries() {
        // Independently calculated synthetic known-answer examples:
        // first 100 kWh at PKR 10.54, the remainder at PKR 13.01.
        val expected = listOf(169L to 195_169L, 170L to 196_470L, 199L to 234_199L, 200L to 235_500L)
        for ((units, amount) in expected) {
            val c = cost(units * 100, DomesticClass.PROTECTED)
            assertEquals(amount, c.energyChargePaisa)
            assertEquals(45_000L, c.fixedChargePaisa)
            assertEquals(amount + 45_000L, c.modelledBasePaisa)
        }
        assertEquals(TariffUnavailableReason.CATEGORY_NOT_APPLICABLE,
            reason(scenario(20_100, DomesticClass.PROTECTED)))
    }

    @Test fun unprotectedUsesWholeBillSlabNotProgressiveSlabs() {
        assertEquals(224_400L, cost(10_000, DomesticClass.UNPROTECTED).energyChargePaisa)
        assertEquals(491_470L, cost(17_000, DomesticClass.UNPROTECTED).energyChargePaisa)
        assertEquals(575_309L, cost(19_900, DomesticClass.UNPROTECTED).energyChargePaisa)
        assertEquals(578_200L, cost(20_000, DomesticClass.UNPROTECTED).energyChargePaisa)
        val above = cost(20_100, DomesticClass.UNPROTECTED)
        assertEquals(665_310L, above.energyChargePaisa)
        assertEquals(52_500L, above.fixedChargePaisa)
    }

    @Test fun lifelineUsesSelectedRateAndExplicitConnectionRequirements() {
        val line = ResidentialSupply(true, 100, true)
        assertEquals(19_750L, cost(5_000, DomesticClass.LIFELINE, line).energyChargePaisa)
        assertEquals(39_474L, cost(5_100, DomesticClass.LIFELINE, line).energyChargePaisa)
        assertEquals(77_400L, cost(10_000, DomesticClass.LIFELINE, line).energyChargePaisa)
        assertEquals(TariffUnavailableReason.CATEGORY_NOT_APPLICABLE,
            reason(scenario(10_100, DomesticClass.LIFELINE, line)))
        assertEquals(TariffUnavailableReason.CATEGORY_NOT_APPLICABLE,
            reason(scenario(5_000, DomesticClass.LIFELINE, supply)))
        assertEquals(TariffUnavailableReason.CATEGORY_NOT_APPLICABLE,
            reason(scenario(5_000, DomesticClass.LIFELINE, line.copy(singlePhase = null))))
    }

    @Test fun zeroEnergyDoesNotInventUnknownNonLifelineFixedCharge() {
        for (category in listOf(DomesticClass.PROTECTED, DomesticClass.UNPROTECTED)) {
            val c = cost(0, category)
            assertEquals(0L, c.energyChargePaisa)
            assertNull(c.fixedChargePaisa)
            assertNull(c.modelledBasePaisa)
        }
        val c = cost(0, DomesticClass.LIFELINE, ResidentialSupply(true, 100, true))
        assertEquals(0L, c.energyChargePaisa)
        assertEquals(0L, c.fixedChargePaisa)
        assertEquals(7_500L, c.minimumMonthlyPaisa)
        assertEquals(7_500L, c.modelledBasePaisa)
    }

    @Test fun unknownSanctionedLoadLeavesFixedAndBaseUnknown() {
        val c = cost(17_000, DomesticClass.PROTECTED, supply.copy(sanctionedLoadHundredthsKw = null))
        assertEquals(196_470L, c.energyChargePaisa)
        assertNull(c.fixedChargePaisa)
        assertNull(c.modelledBasePaisa)
        assertEquals(UnmodelledCharge.values().toSet(), c.unmodelled.toSet())
        assertEquals(IescoTariff2026.VERSION, c.version)
    }

    @Test fun exactHundredthsAndFixedChargeRounding() {
        val c = cost(10_001, DomesticClass.PROTECTED, supply.copy(sanctionedLoadHundredthsKw = 123L))
        // PKR 1054 + 0.01 kWh * 13.01 => 1054.1301 -> 1054.13.
        assertEquals(105_413L, c.energyChargePaisa)
        assertEquals(36_900L, c.fixedChargePaisa)
        // 0.01 kWh * PKR 10.54 = 10.54 paisa, rounded to 11 paisa.
        assertEquals(11L, cost(1, DomesticClass.PROTECTED).energyChargePaisa)
        assertEquals(472_000_000L, cost(MAX_MONTHLY_UNITS_HUNDREDTHS, DomesticClass.UNPROTECTED).energyChargePaisa)
    }

    @Test fun invalidUnitsOrUnsupportedConnectionsFailClosed() {
        assertEquals(TariffUnavailableReason.INVALID_UNITS, reason(scenario(-1, DomesticClass.UNPROTECTED)))
        assertEquals(TariffUnavailableReason.INVALID_UNITS, reason(scenario(Long.MAX_VALUE, DomesticClass.UNPROTECTED)))
        assertEquals(TariffUnavailableReason.UNSUPPORTED_CONNECTION,
            reason(scenario(17_000, DomesticClass.PROTECTED, supply.copy(a1NonTouPostpaidConfirmed = false))))
        assertEquals(TariffUnavailableReason.UNSUPPORTED_CONNECTION,
            reason(scenario(17_000, DomesticClass.PROTECTED, supply.copy(sanctionedLoadHundredthsKw = 500))))
    }

    @Test fun crossVersionUnknownAndAbnormalPeriodsDoNotGetRates() {
        val cross = BillingWindow(LocalDate.of(2026, 1, 28), LocalDate.of(2026, 2, 28), true)
        val later = BillingWindow(LocalDate.of(2026, 12, 28), LocalDate.of(2027, 1, 28), true)
        assertEquals(TariffUnavailableReason.UNSUPPORTED_PERIOD, reason(scenario(17_000, DomesticClass.PROTECTED, period = cross)))
        assertEquals(TariffUnavailableReason.UNSUPPORTED_PERIOD, reason(scenario(17_000, DomesticClass.PROTECTED, period = later)))
        assertEquals(TariffUnavailableReason.INVALID_BILLING_WINDOW,
            reason(scenario(17_000, DomesticClass.PROTECTED, period = window.copy(normalMonthlyTreatmentConfirmed = false))))
        assertEquals(TariffUnavailableReason.INVALID_BILLING_WINDOW,
            reason(scenario(17_000, DomesticClass.PROTECTED, period = window.copy(reading = window.previousReading))))
    }

    @Test fun catalogRejectsOverlappingVersionsAndNeverFillsGaps() {
        val original = IescoTariff2026.schedule
        val classes = DomesticClass.values().associateWith { original.tariff(it) }
        val overlap = TariffSchedule("synthetic-overlap", LocalDate.of(2026, 12, 1), LocalDate.of(2027, 1, 31),
            LocalDate.of(2026, 12, 9), IescoTariff2026.SOURCE, IescoTariff2026.NOTIFICATION, classes)
        assertThrows(IllegalArgumentException::class.java) { TariffCatalog(listOf(original, overlap)) }
        assertEquals(TariffUnavailableReason.UNSUPPORTED_PERIOD,
            reason(scenario(17_000, DomesticClass.PROTECTED, catalog = TariffCatalog(emptyList()))))
        val next = TariffSchedule("synthetic-2027", LocalDate.of(2027, 1, 1), LocalDate.of(2027, 12, 31),
            LocalDate.of(2027, 1, 1), IescoTariff2026.SOURCE, IescoTariff2026.NOTIFICATION, classes)
        val catalog = TariffCatalog(listOf(next, original))
        val period = BillingWindow(LocalDate.of(2027, 1, 28), LocalDate.of(2027, 2, 28), true)
        val c = (scenario(17_000, DomesticClass.PROTECTED, period = period, catalog = catalog) as TariffScenarioResult.Available).scenario
        assertEquals("synthetic-2027", c.version)
    }
}
