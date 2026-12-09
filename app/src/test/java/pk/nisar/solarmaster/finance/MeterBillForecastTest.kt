package pk.nisar.solarmaster.finance

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.core.finance.*
import java.time.LocalDate

class MeterBillForecastTest {
    private val today = LocalDate.of(2026, 12, 9)
    private val now = MeterAccounting.startOf(today) + 3_600_000
    private val start = LocalDate.of(2026, 11, 28)
    private val end = LocalDate.of(2026, 12, 28)
    private val window = BillingWindow(start, end, true)
    private val billing = WindowOutlook(end, 19, 11_000, 16_900, 17_000, 19_900)
    private val outlook = Outlook(OutlookRisk.WATCH,
        WindowOutlook(today.withDayOfMonth(1).plusMonths(1), 23, 8000, 16_000, 18_000, 21_000),
        billing, 100, 300, 500, 14, 10, 6, 5, emptyList(),
        OutlookScope.CALENDAR_AND_BILLING, DataQuality.GOOD)
    private val input = MeterBillProjectionInput(0, 0, now, now - 30_000, now - 60_000, true,
        start, WindowUsage(11_000, 0, true), outlook, now - 10_000, window,
        ResidentialSupply(true, 150, true), DomesticClass.PROTECTED, IescoTariff2026.VERSION)

    private fun value(i: MeterBillProjectionInput = input) =
        (MeterBillForecast.project(i) as MeterBillProjectionResult.Available).value
    private fun reason(i: MeterBillProjectionInput) =
        (MeterBillForecast.project(i) as MeterBillProjectionResult.Unavailable).reason

    @Test fun usesOnlyBillingWindowAndReturnsConditionalRange() {
        val p = value()
        assertEquals(0, p.meter)
        assertEquals(11_000L, p.usedHundredths)
        assertEquals(14, p.qualifiedDays)
        assertEquals(16_900L, p.low.unitsHundredths)
        assertEquals(17_000L, p.typical.unitsHundredths)
        assertEquals(19_900L, p.high.unitsHundredths)
        assertEquals(241_470L, p.typical.modelledBasePaisa)
        assertEquals(end, p.typical.window.reading)
        assertTrue(p.typical.unmodelled.isNotEmpty())
    }

    @Test fun cannotAssignWholeHouseForecastToBothMeters() {
        assertEquals(ProjectionUnavailable.METER_NOT_CONFIRMED_ACTIVE, reason(input.copy(meter = 1)))
        assertEquals(ProjectionUnavailable.METER_NOT_CONFIRMED_ACTIVE, reason(input.copy(activeMeter = null)))
        assertEquals(ProjectionUnavailable.SOURCE_OR_METER_IDENTITY_UNKNOWN,
            reason(input.copy(sourceAndMeterIdentityConfirmed = false)))
        assertEquals(1, value(input.copy(meter = 1, activeMeter = 1)).meter)
    }

    @Test fun staleFutureAndPreSelectionReadingsRefused() {
        for (time in listOf(null, now + 1, now - MeterAccounting.MAX_AGE_MS - 1, now - 70_000))
            assertEquals(ProjectionUnavailable.STALE_COUNTER, reason(input.copy(observedAt = time)))
    }

    @Test fun uncertainIncompleteOrUnknownUseIsNotZero() {
        for (usage in listOf(null, WindowUsage(11_000, 1, true), WindowUsage(11_000, 0, false),
            WindowUsage(-1, 0, true)))
            assertEquals(ProjectionUnavailable.BILLING_USAGE_INCOMPLETE_OR_UNCERTAIN,
                reason(input.copy(billingUsage = usage)))
    }

    @Test fun calendarOnlySparseAndStaleForecastsRefused() {
        for (f in listOf(null, outlook.copy(billing = null, scope = OutlookScope.CALENDAR_ONLY),
            outlook.copy(quality = DataQuality.STALE), outlook.copy(quality = DataQuality.SPARSE),
            outlook.copy(qualifiedDays = 6), outlook.copy(qualifiedDays = MeterOutlook.LOOKBACK_DAYS + 1),
            outlook.copy(qualifiedDays = Int.MAX_VALUE)))
            assertEquals(ProjectionUnavailable.FORECAST_UNAVAILABLE_OR_STALE, reason(input.copy(outlook = f)))
        for (issued in listOf(null, now + 1, now - 30_001))
            assertEquals(ProjectionUnavailable.FORECAST_UNAVAILABLE_OR_STALE,
                reason(input.copy(outlookGeneratedAt = issued)))
    }

    @Test fun noConfirmedPeriodOrEstimatedDateMismatchRefused() {
        assertEquals(ProjectionUnavailable.BILLING_WINDOW_UNCONFIRMED, reason(input.copy(window = null)))
        assertEquals(ProjectionUnavailable.BILLING_WINDOW_UNCONFIRMED,
            reason(input.copy(window = window.copy(normalMonthlyTreatmentConfirmed = false))))
        assertEquals(ProjectionUnavailable.FORECAST_WINDOW_MISMATCH,
            reason(input.copy(billStart = start.minusDays(1))))
        assertEquals(ProjectionUnavailable.FORECAST_WINDOW_MISMATCH,
            reason(input.copy(outlook = outlook.copy(billing = billing.copy(windowEnd = end.plusDays(1))))))
        assertEquals(ProjectionUnavailable.FORECAST_WINDOW_MISMATCH,
            reason(input.copy(outlook = outlook.copy(billing = billing.copy(usedUpper = 10_999)))))
        assertEquals(ProjectionUnavailable.FORECAST_WINDOW_MISMATCH,
            reason(input.copy(outlook = outlook.copy(billing = billing.copy(daysLeft = 18)))))
    }

    @Test fun rejectsDisorderedOrOverflowingRange() {
        for (b in listOf(billing.copy(lowEnd = 10_999), billing.copy(typicalEnd = 16_800),
            billing.copy(highEnd = 16_999), billing.copy(highEnd = Long.MAX_VALUE)))
            assertEquals(ProjectionUnavailable.INVALID_RANGE, reason(input.copy(outlook = outlook.copy(billing = b))))
    }

    @Test fun missingRateEvidenceAndProtectedLimitCrossingNeverSilentlyPrice() {
        assertEquals(ProjectionUnavailable.TARIFF_ASSUMPTIONS_UNKNOWN, reason(input.copy(supply = null)))
        assertEquals(ProjectionUnavailable.TARIFF_ASSUMPTIONS_UNKNOWN, reason(input.copy(assumedClass = null)))
        val over = input.copy(outlook = outlook.copy(billing = billing.copy(highEnd = 20_100)))
        val result = MeterBillForecast.project(over) as MeterBillProjectionResult.Unavailable
        assertEquals(ProjectionUnavailable.TARIFF_NOT_APPLICABLE_TO_FULL_RANGE, result.reason)
        assertEquals(TariffUnavailableReason.CATEGORY_NOT_APPLICABLE, result.tariffReason)
        assertEquals(665_310L, value(over.copy(assumedClass = DomesticClass.UNPROTECTED)).high.energyChargePaisa)
    }

    @Test fun explicitlyConfirmedTariffVersionMustMatchTheWholeBillingWindow() {
        for (version in listOf(null, "", " IESCO-SRO-279-I-2026", "x".repeat(65)))
            assertEquals(ProjectionUnavailable.TARIFF_ASSUMPTIONS_UNKNOWN,
                reason(input.copy(confirmedTariffVersion = version)))
        assertEquals(ProjectionUnavailable.TARIFF_VERSION_MISMATCH,
            reason(input.copy(confirmedTariffVersion = "IESCO-other-version")))
        val missingSchedule = MeterBillForecast.project(input, TariffCatalog(emptyList())) as MeterBillProjectionResult.Unavailable
        assertEquals(ProjectionUnavailable.TARIFF_NOT_APPLICABLE_TO_FULL_RANGE, missingSchedule.reason)
        assertEquals(TariffUnavailableReason.UNSUPPORTED_PERIOD, missingSchedule.tariffReason)
        val available = value()
        assertEquals(listOf(IescoTariff2026.VERSION, IescoTariff2026.VERSION, IescoTariff2026.VERSION),
            listOf(available.low.version, available.typical.version, available.high.version))
    }

    @Test fun unknownLoadProducesEnergyOnlyNotACompleteBaseAmount() {
        val p = value(input.copy(supply = ResidentialSupply(true, null, true)))
        assertEquals(196_470L, p.typical.energyChargePaisa)
        assertNull(p.typical.fixedChargePaisa)
        assertNull(p.typical.modelledBasePaisa)
    }
}
