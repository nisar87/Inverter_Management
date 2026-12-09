package pk.nisar.solarmaster.core.finance

import pk.nisar.solarmaster.core.DataQuality
import pk.nisar.solarmaster.core.MeterAccounting
import pk.nisar.solarmaster.core.MeterOutlook
import pk.nisar.solarmaster.core.Outlook
import pk.nisar.solarmaster.core.OutlookScope
import pk.nisar.solarmaster.core.WindowUsage
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * Conditional single-meter price range. The caller supplies existing, source-bound
 * billing evidence from the authoritative ledger; nothing is polled or allocated here.
 * The confirmed billing window and classification/connection evidence are intentionally
 * explicit: an estimated next reading date is not a confirmed ordinary billing cycle.
 * This calculation does not grant protected status or a permission to switch meters.
 */
internal data class MeterBillProjectionInput(
    val meter: Int,
    val activeMeter: Int?,
    val nowMs: Long,
    val observedAt: Long?,
    val selectedAt: Long?,
    val sourceAndMeterIdentityConfirmed: Boolean,
    val billStart: LocalDate?,
    val billingUsage: WindowUsage?,
    val outlook: Outlook?,
    /** Explicit issuance of the outlook derived from the same observation. */
    val outlookGeneratedAt: Long?,
    val window: BillingWindow?,
    val supply: ResidentialSupply?,
    val assumedClass: DomesticClass?,
    /** Version explicitly confirmed for these billing terms. Never fill from
     * the app's default catalog when adapting authoritative evidence. */
    val confirmedTariffVersion: String?
)

internal enum class ProjectionUnavailable {
    METER_NOT_CONFIRMED_ACTIVE, SOURCE_OR_METER_IDENTITY_UNKNOWN, STALE_COUNTER,
    BILLING_USAGE_INCOMPLETE_OR_UNCERTAIN, FORECAST_UNAVAILABLE_OR_STALE,
    BILLING_WINDOW_UNCONFIRMED, FORECAST_WINDOW_MISMATCH, INVALID_RANGE,
    TARIFF_ASSUMPTIONS_UNKNOWN, TARIFF_VERSION_MISMATCH, TARIFF_NOT_APPLICABLE_TO_FULL_RANGE
}

internal data class MeterBillProjection(
    val meter: Int,
    val generatedAt: Long,
    val observedAt: Long,
    val qualifiedDays: Int,
    val usedHundredths: Long,
    val low: BaseChargeScenario,
    val typical: BaseChargeScenario,
    val high: BaseChargeScenario
)

internal sealed class MeterBillProjectionResult {
    data class Available(val value: MeterBillProjection) : MeterBillProjectionResult()
    data class Unavailable(
        val reason: ProjectionUnavailable,
        val tariffReason: TariffUnavailableReason? = null
    ) : MeterBillProjectionResult()
}

internal object MeterBillForecast {
    fun project(input: MeterBillProjectionInput,
                catalog: TariffCatalog = IescoTariff2026.catalog): MeterBillProjectionResult {
        fun no(reason: ProjectionUnavailable, detail: TariffUnavailableReason? = null) =
            MeterBillProjectionResult.Unavailable(reason, detail)
        if (input.meter !in 0..1 || input.activeMeter != input.meter)
            return no(ProjectionUnavailable.METER_NOT_CONFIRMED_ACTIVE)
        if (!input.sourceAndMeterIdentityConfirmed)
            return no(ProjectionUnavailable.SOURCE_OR_METER_IDENTITY_UNKNOWN)
        val observed = input.observedAt ?: return no(ProjectionUnavailable.STALE_COUNTER)
        val selected = input.selectedAt ?: return no(ProjectionUnavailable.STALE_COUNTER)
        if (input.nowMs <= 0 || selected <= 0 || observed < selected || observed > input.nowMs ||
            !MeterAccounting.isRecent(observed, input.nowMs))
            return no(ProjectionUnavailable.STALE_COUNTER)
        val usage = input.billingUsage
        if (usage == null || !usage.complete || usage.uncertain != 0L ||
            usage.assigned !in 0..MAX_MONTHLY_UNITS_HUNDREDTHS)
            return no(ProjectionUnavailable.BILLING_USAGE_INCOMPLETE_OR_UNCERTAIN)
        val forecast = input.outlook
        val billing = forecast?.billing
        val issued = input.outlookGeneratedAt
        if (forecast == null || billing == null || issued == null || issued !in observed..input.nowMs ||
            forecast.quality != DataQuality.GOOD ||
            forecast.scope != OutlookScope.CALENDAR_AND_BILLING ||
            forecast.qualifiedDays !in MeterOutlook.MIN_RELIABLE_DAYS..MeterOutlook.LOOKBACK_DAYS)
            return no(ProjectionUnavailable.FORECAST_UNAVAILABLE_OR_STALE)
        val window = input.window
        if (window == null || !window.supportedShape() || input.billStart == null)
            return no(ProjectionUnavailable.BILLING_WINDOW_UNCONFIRMED)
        val today = MeterAccounting.date(input.nowMs)
        if (window.previousReading != input.billStart ||
            today < window.previousReading || today >= window.reading ||
            billing.windowEnd != window.reading || billing.usedUpper != usage.assigned ||
            billing.daysLeft.toLong() != ChronoUnit.DAYS.between(today, window.reading))
            return no(ProjectionUnavailable.FORECAST_WINDOW_MISMATCH)
        if (billing.lowEnd < usage.assigned || billing.typicalEnd < billing.lowEnd ||
            billing.highEnd < billing.typicalEnd || billing.highEnd > MAX_MONTHLY_UNITS_HUNDREDTHS)
            return no(ProjectionUnavailable.INVALID_RANGE)
        val supply = input.supply ?: return no(ProjectionUnavailable.TARIFF_ASSUMPTIONS_UNKNOWN)
        val category = input.assumedClass ?: return no(ProjectionUnavailable.TARIFF_ASSUMPTIONS_UNKNOWN)
        val confirmedVersion = input.confirmedTariffVersion
            ?.takeIf { it.matches(Regex("[A-Za-z0-9_.-]{1,64}")) }
            ?: return no(ProjectionUnavailable.TARIFF_ASSUMPTIONS_UNKNOWN)
        val schedule = catalog.forWindow(window) ?: return no(
            ProjectionUnavailable.TARIFF_NOT_APPLICABLE_TO_FULL_RANGE, TariffUnavailableReason.UNSUPPORTED_PERIOD)
        if (schedule.version != confirmedVersion) return no(ProjectionUnavailable.TARIFF_VERSION_MISMATCH)
        val scenarios = mutableListOf<BaseChargeScenario>()
        for (units in listOf(billing.lowEnd, billing.typicalEnd, billing.highEnd)) {
            when (val cost = DomesticTariffEngine.scenario(TariffScenario(window, supply, category, units), catalog)) {
                is TariffScenarioResult.Available -> scenarios.add(cost.scenario)
                is TariffScenarioResult.Unavailable -> return no(
                    ProjectionUnavailable.TARIFF_NOT_APPLICABLE_TO_FULL_RANGE, cost.reason)
            }
        }
        // Do not automatically change classification if high usage crosses its
        // threshold. Never claim a narrower range by dropping that scenario.
        return MeterBillProjectionResult.Available(MeterBillProjection(input.meter, input.nowMs, observed,
            forecast.qualifiedDays, usage.assigned, scenarios[0], scenarios[1], scenarios[2]))
    }
}
