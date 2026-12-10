package pk.nisar.solarmaster.core.finance

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/** Billing arithmetic only. Never controls equipment, allocates meter use, or chooses
 * a customer's actual billing classification. All energy and currency use hundredths. */
internal enum class DomesticClass { LIFELINE, PROTECTED, UNPROTECTED }
internal enum class EnergyRule { ALL_UNITS_AT_SELECTED_RATE, ONE_PREVIOUS_SLAB }

internal const val MAX_MONTHLY_UNITS_HUNDREDTHS = 10_000_000L

/** Start/end are consecutive confirmed physical reading dates, not calendar boundaries.
 * Normal monthly treatment must be independently established; dates alone cannot prove it.
 * Abnormal, estimated, prorated, corrected or transitional bills are not modelled. */
internal data class BillingWindow(
    val previousReading: LocalDate,
    val reading: LocalDate,
    val normalMonthlyTreatmentConfirmed: Boolean
) {
    fun supportedShape(): Boolean = normalMonthlyTreatmentConfirmed &&
        previousReading.year in 2000..2100 && reading.year in 2000..2100 &&
        ChronoUnit.DAYS.between(previousReading, reading) in 28L..31L
}

/** A-1(a) standard, postpaid, non-ToU residential supply. Load is hundredths of a
 * sanctioned kW, NOT inverter capacity, current demand or the meter's current rating. */
internal data class ResidentialSupply(
    val a1NonTouPostpaidConfirmed: Boolean,
    val sanctionedLoadHundredthsKw: Long?,
    val singlePhase: Boolean?
) {
    fun supported(): Boolean = a1NonTouPostpaidConfirmed &&
        (sanctionedLoadHundredthsKw == null || sanctionedLoadHundredthsKw in 1L..499L)
    fun supportsLifelineScenario(): Boolean = singlePhase == true &&
        sanctionedLoadHundredthsKw?.let { it in 1L..100L } == true
}

/** A versioned schedule uses GoP applicable consumer rates, not NEPRA determined
 * unsubsidized utility cost. Ceiling and rates are inclusive integer hundredths. */
internal data class TariffBand(
    val ceilingHundredths: Long,
    val energyPaisaPerKwh: Long,
    val fixedPaisaPerKwMonth: Long
)

internal data class ClassTariff(
    val bands: List<TariffBand>,
    val energyRule: EnergyRule,
    val minimumMonthlyPaisa: Long? = null
)

internal class TariffSchedule(
    val version: String,
    val effectiveFrom: LocalDate,
    val supportedThrough: LocalDate,
    val verifiedOn: LocalDate,
    val sourceUrl: String,
    val notificationUrl: String,
    classes: Map<DomesticClass, ClassTariff>
) {
    private val rates = classes.mapValues { (_, tariff) -> tariff.copy(bands = tariff.bands.toList()) }

    init {
        require(version.isNotBlank() && sourceUrl.startsWith("https://") && notificationUrl.startsWith("https://"))
        require(effectiveFrom <= verifiedOn && verifiedOn <= supportedThrough)
        require(rates.keys == DomesticClass.values().toSet())
        rates.forEach { (category, tariff) ->
            val bands = tariff.bands
            require(bands.isNotEmpty() && bands.size <= 16)
            require(bands.all { it.ceilingHundredths in 1..MAX_MONTHLY_UNITS_HUNDREDTHS &&
                it.energyPaisaPerKwh in 1L..100_000L && it.fixedPaisaPerKwMonth in 0L..1_000_000L })
            require(bands.zipWithNext().all { (a, b) -> a.ceilingHundredths < b.ceilingHundredths })
            // The only supported previous-slab implementation has at most two bands.
            require(tariff.energyRule != EnergyRule.ONE_PREVIOUS_SLAB || bands.size <= 2)
            require(bands.last().ceilingHundredths == when (category) {
                DomesticClass.LIFELINE -> 10_000L
                DomesticClass.PROTECTED -> 20_000L
                DomesticClass.UNPROTECTED -> MAX_MONTHLY_UNITS_HUNDREDTHS
            })
            require(tariff.minimumMonthlyPaisa == null ||
                (tariff.minimumMonthlyPaisa in 0L..1_000_000L && bands.all { it.fixedPaisaPerKwMonth == 0L }))
        }
    }

    internal fun tariff(category: DomesticClass): ClassTariff = rates.getValue(category)
}

/** Reject conflicting effective intervals. A gap is unsupported, not an invitation
 * to carry forward a rate from another billing period. */
internal class TariffCatalog(schedules: List<TariffSchedule>) {
    private val versions = schedules.sortedBy { it.effectiveFrom }
    /** Every verified schedule, oldest first (GAP-08 renewal reads their dates). */
    val schedules: List<TariffSchedule> get() = versions
    init {
        require(versions.map { it.version }.distinct().size == versions.size)
        require(versions.zipWithNext().all { (a, b) -> a.supportedThrough < b.effectiveFrom })
    }
    fun forWindow(window: BillingWindow): TariffSchedule? =
        if (!window.supportedShape()) null else versions.singleOrNull {
            window.previousReading >= it.effectiveFrom && window.reading <= it.supportedThrough
        }
}

/** Explicit scenario, NOT the actual category or an authoritative tariff quote.
 * Caller must supply the normal billing window and the residential connection evidence.
 * This pure module does not query Room, a provider, or a phone's authority state. */
internal data class TariffScenario(
    val window: BillingWindow,
    val supply: ResidentialSupply,
    val assumedClass: DomesticClass,
    val unitsHundredths: Long
)

internal enum class TariffUnavailableReason {
    INVALID_BILLING_WINDOW, UNSUPPORTED_PERIOD, UNSUPPORTED_CONNECTION, INVALID_UNITS,
    CATEGORY_NOT_APPLICABLE
}

internal enum class UnmodelledCharge {
    FUEL_PRICE_ADJUSTMENT, QUARTERLY_ADJUSTMENT, TAXES_AND_DUTIES, SURCHARGES_AND_FEES,
    SUBSIDIES_OR_CREDITS_NOT_IN_RATE, ARREARS_AND_OTHER_BILL_ADJUSTMENTS, DISCO_BILL_ROUNDING
}

internal data class BaseChargeScenario(
    val version: String,
    val verifiedOn: LocalDate,
    val sourceUrl: String,
    val window: BillingWindow,
    val assumedClass: DomesticClass,
    val unitsHundredths: Long,
    val energyChargePaisa: Long,
    /** Null if sanctioned load or the zero-use fixed-charge bracket is not established. */
    val fixedChargePaisa: Long?,
    val minimumMonthlyPaisa: Long?,
    /** NOT total payable. Null when a required base component is unknown. */
    val modelledBasePaisa: Long?,
    val unmodelled: List<UnmodelledCharge> = UnmodelledCharge.values().toList()
)

internal sealed class TariffScenarioResult {
    data class Available(val scenario: BaseChargeScenario) : TariffScenarioResult()
    data class Unavailable(val reason: TariffUnavailableReason) : TariffScenarioResult()
}

internal object IescoTariff2026 {
    const val VERSION = "IESCO-SRO-279-I-2026"
    const val SOURCE = "https://iesco.com.pk/index.php/tariff-guide"
    const val NOTIFICATION = "https://nepra.org.pk/tariff/Tariff/Notifications/2026/02%20Feb/S.R.O.%20279%281%292026%20dated%2012-02-2026.pdf"

    // The supported end is a conservative CY2026 engineering limit, not a claim
    // that the tariff legally expires on this date. Prospective use is conditional
    // on rates remaining unchanged; no schedule has been verified for CY2027.
    private fun b(ceilingKwh: Long, energyPaisa: Long, fixedPaisa: Long) =
        TariffBand(ceilingKwh * 100, energyPaisa, fixedPaisa)

    val schedule = TariffSchedule(
        VERSION, LocalDate.of(2026, 2, 12), LocalDate.of(2026, 12, 31), LocalDate.of(2026, 12, 9),
        SOURCE, NOTIFICATION,
        mapOf(
            DomesticClass.LIFELINE to ClassTariff(
                listOf(b(50, 395, 0), b(100, 774, 0)), EnergyRule.ALL_UNITS_AT_SELECTED_RATE, 7_500L),
            DomesticClass.PROTECTED to ClassTariff(
                listOf(b(100, 1054, 20_000), b(200, 1301, 30_000)), EnergyRule.ONE_PREVIOUS_SLAB),
            DomesticClass.UNPROTECTED to ClassTariff(
                listOf(b(100, 2244, 27_500), b(200, 2891, 30_000), b(300, 3310, 35_000),
                    b(400, 3646, 40_000), b(500, 3895, 50_000), b(600, 4022, 67_500),
                    b(700, 4185, 67_500), b(MAX_MONTHLY_UNITS_HUNDREDTHS / 100, 4720, 67_500)),
                EnergyRule.ALL_UNITS_AT_SELECTED_RATE)
        )
    )
    val catalog = TariffCatalog(listOf(schedule))
}

/**
 * GAP-08: what the owner is told when a period is not covered by a verified schedule. Costs are never guessed: they come back only
 * when a schedule from an official notification (with its source and effective dates) is added to the catalog. Adding one is a
 * data change in [IescoTariff2026.catalog]'s list, reviewed like code.
 */
internal object TariffRenewal {
    fun lastVerifiedDay(catalog: TariffCatalog = IescoTariff2026.catalog): LocalDate? = catalog.schedules.maxOfOrNull { it.supportedThrough }
    fun covered(day: LocalDate, catalog: TariffCatalog = IescoTariff2026.catalog): Boolean =
        catalog.schedules.any { !day.isBefore(it.effectiveFrom) && !day.isAfter(it.supportedThrough) }
    fun message(today: LocalDate, catalog: TariffCatalog = IescoTariff2026.catalog): String? {
        if (covered(today, catalog)) return null
        val last = lastVerifiedDay(catalog) ?: return "No verified tariff schedule is available, so costs are not estimated."
        return "The tariff for this period is not yet verified. The verified IESCO schedule ends on ${last}; costs are estimated again " +
            "once the official notification for the new period is added. Units and meter budgets are not affected."
    }
}

internal object DomesticTariffEngine {
    // Rate in paisa/kWh multiplied by energy hundredths yields 1/100 paisa.
    // Sum exact scaled products first, round the energy component once; fixed
    // charge rounded independently. This is model rounding, not verified DISCO
    // invoice rounding. Bounds plus BigDecimal prevent overflow or binary drift.
    private fun product(units: Long, rate: Long): BigDecimal =
        BigDecimal.valueOf(units).multiply(BigDecimal.valueOf(rate))
    private fun paisa(scaled: BigDecimal): Long =
        scaled.movePointLeft(2).setScale(0, RoundingMode.HALF_UP).longValueExact()

    fun scenario(input: TariffScenario, catalog: TariffCatalog = IescoTariff2026.catalog): TariffScenarioResult {
        fun no(reason: TariffUnavailableReason) = TariffScenarioResult.Unavailable(reason)
        if (!input.window.supportedShape()) return no(TariffUnavailableReason.INVALID_BILLING_WINDOW)
        val schedule = catalog.forWindow(input.window) ?: return no(TariffUnavailableReason.UNSUPPORTED_PERIOD)
        if (!input.supply.supported()) return no(TariffUnavailableReason.UNSUPPORTED_CONNECTION)
        val units = input.unitsHundredths
        if (units !in 0..MAX_MONTHLY_UNITS_HUNDREDTHS) return no(TariffUnavailableReason.INVALID_UNITS)
        if (input.assumedClass == DomesticClass.LIFELINE && !input.supply.supportsLifelineScenario())
            return no(TariffUnavailableReason.CATEGORY_NOT_APPLICABLE)
        val tariff = schedule.tariff(input.assumedClass)
        val i = tariff.bands.indexOfFirst { units <= it.ceilingHundredths }
        if (i < 0) return no(TariffUnavailableReason.CATEGORY_NOT_APPLICABLE)
        val band = tariff.bands[i]
        val scaledEnergy = if (tariff.energyRule == EnergyRule.ONE_PREVIOUS_SLAB && i > 0) {
            val previous = tariff.bands[i - 1]
            product(previous.ceilingHundredths, previous.energyPaisaPerKwh)
                .add(product(units - previous.ceilingHundredths, band.energyPaisaPerKwh))
        } else product(units, band.energyPaisaPerKwh)
        val energy = paisa(scaledEnergy)
        val fixed = when {
            band.fixedPaisaPerKwMonth == 0L -> 0L
            // The published positive-unit bands do not unambiguously establish
            // the non-lifeline fixed-charge slab for a zero-unit bill.
            units == 0L -> null
            else -> input.supply.sanctionedLoadHundredthsKw?.let {
                paisa(product(it, band.fixedPaisaPerKwMonth))
            }
        }
        val base = fixed?.let { maxOf(Math.addExact(energy, it), tariff.minimumMonthlyPaisa ?: 0L) }
        return TariffScenarioResult.Available(BaseChargeScenario(schedule.version, schedule.verifiedOn,
            schedule.sourceUrl, input.window, input.assumedClass, units, energy, fixed,
            tariff.minimumMonthlyPaisa, base))
    }
}
