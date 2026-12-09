package pk.nisar.solarmaster.core.finance

import pk.nisar.solarmaster.core.BillDetails
import java.time.LocalDate
import java.time.YearMonth
import java.time.temporal.ChronoUnit

/** Read-only projection of existing confirmed rows. No account number, identifier,
 * OCR text or storage operation is needed by the financial presentation. */
internal data class RecordedBill(val meter: Int, val revision: Int, val details: BillDetails)

internal enum class BillHistoryIssue { INVALID_METER, INVALID_RECORD, CONFLICTING_REVISIONS, TOO_MANY_RECORDS }
internal sealed class RecordedBillHistory {
    object Empty : RecordedBillHistory()
    data class Available(val recent: List<RecordedBill>, val confirmedReadingCount: Int) : RecordedBillHistory()
    data class Unavailable(val reason: BillHistoryIssue) : RecordedBillHistory()
}

internal object BillFinancialHistory {
    const val MAX_RECORDS = 100
    private const val MAX_MONEY_PAISE = 100_000_000_000_000L

    internal fun valid(row: RecordedBill, meter: Int, today: LocalDate): Boolean =
        row.meter == meter && meter in 0..1 && row.revision > 0 &&
            runCatching {
                row.details.validate(today)
                val date = LocalDate.parse(row.details.readingDate)
                date.year in 2000..2100 &&
                    row.details.units in 0..MAX_MONTHLY_UNITS_HUNDREDTHS &&
                    listOfNotNull(row.details.amount, row.details.fpa, row.details.taxes,
                        row.details.fees, row.details.subsidy).all { it in -MAX_MONEY_PAISE..MAX_MONEY_PAISE }
            }.getOrDefault(false)

    /**
     * Retains latest confirmed revision per reading date, with a maximum of six
     * visible recent readings. These are actual invoice amounts, not modeled costs.
     * Reading dates alone do not prove billing-month continuity or account identity.
     * No sum of revisions or aggregate across unverified accounts is produced.
     */
    fun review(meter: Int, today: LocalDate, rows: List<RecordedBill>): RecordedBillHistory {
        fun no(reason: BillHistoryIssue) = RecordedBillHistory.Unavailable(reason)
        if (meter !in 0..1) return no(BillHistoryIssue.INVALID_METER)
        if (rows.size > MAX_RECORDS) return no(BillHistoryIssue.TOO_MANY_RECORDS)
        if (rows.isEmpty()) return RecordedBillHistory.Empty
        if (rows.any { !valid(it, meter, today) }) return no(BillHistoryIssue.INVALID_RECORD)
        val revisions = rows.groupBy { it.details.readingDate to it.revision }
        if (revisions.values.any { it.distinct().size != 1 }) return no(BillHistoryIssue.CONFLICTING_REVISIONS)
        val latest = rows.groupBy { it.details.readingDate }.values
            .map { group -> group.maxByOrNull { it.revision }!! }
            .sortedByDescending { LocalDate.parse(it.details.readingDate) }
        return RecordedBillHistory.Available(latest.take(6), latest.size)
    }
}

/** Future authoritative input; the current database has no verified billing month
 * or identity epoch on every row. Never derive those fields from reading dates. */
internal data class ConfirmedBillingMonth(
    val month: YearMonth,
    val accountEpoch: String,
    val bill: RecordedBill,
    val normalMonthlyTreatmentConfirmed: Boolean
)

internal enum class SixMonthEvidence { INSUFFICIENT, CONTRADICTORY, ABOVE_200_KWH, ALL_AT_OR_BELOW_200_KWH }

/** Checks historical evidence only. The official applicable eligibility rule,
 * lifeline classification, account continuity, future current-month treatment
 * and the actual utility's classification are separate requirements. */
internal object BillingHistoryEvidence {
    fun sixPriorMonths(meter: Int, accountEpoch: String?, target: YearMonth,
                       today: LocalDate, rows: List<ConfirmedBillingMonth>): SixMonthEvidence {
        if (meter !in 0..1 || accountEpoch.isNullOrBlank() ||
            target.year !in 2001..2100 || rows.size > BillFinancialHistory.MAX_RECORDS)
            return SixMonthEvidence.INSUFFICIENT
        val expected = (6L downTo 1L).map { target.minusMonths(it) }
        val periods = rows.filter { it.month in expected && it.bill.meter == meter }
        val latest = mutableListOf<RecordedBill>()
        for (month in expected) {
            val candidates = periods.filter { it.month == month }
            if (candidates.isEmpty()) return SixMonthEvidence.INSUFFICIENT
            if (candidates.any { it.accountEpoch != accountEpoch || !it.normalMonthlyTreatmentConfirmed })
                return SixMonthEvidence.INSUFFICIENT
            if (candidates.any { !BillFinancialHistory.valid(it.bill, meter, today) })
                return SixMonthEvidence.CONTRADICTORY
            if (candidates.map { it.bill.details.readingDate }.distinct().size != 1 ||
                candidates.groupBy { it.bill.revision }.values.any { it.distinct().size != 1 })
                return SixMonthEvidence.CONTRADICTORY
            latest.add(candidates.maxByOrNull { it.bill.revision }!!.bill)
        }
        val dates = latest.map { LocalDate.parse(it.details.readingDate) }
        if (dates.zipWithNext().any { (a, b) -> ChronoUnit.DAYS.between(a, b) !in 28L..31L })
            return SixMonthEvidence.CONTRADICTORY
        return if (latest.any { it.details.units > 20_000L }) SixMonthEvidence.ABOVE_200_KWH
            else SixMonthEvidence.ALL_AT_OR_BELOW_200_KWH
    }
}

/** Not an invoice verification or a tax calculation. A comparison is only
 * meaningful when account/period/classification and normal treatment are proven.
 * Difference is actual billed amount minus modeled base, including any unmodelled
 * items and model error. It must not be presented as a billing discrepancy. */
internal data class HistoricalBaseComparison(
    val actual: RecordedBill,
    val base: BaseChargeScenario,
    val actualMinusBasePaisa: Long?
)

internal object BillBaseReconciliation {
    fun compare(previous: RecordedBill, current: RecordedBill, identityContinuityConfirmed: Boolean,
                today: LocalDate, window: BillingWindow, supply: ResidentialSupply,
                catalog: TariffCatalog = IescoTariff2026.catalog): HistoricalBaseComparison? {
        if (!identityContinuityConfirmed || !BillFinancialHistory.valid(previous, current.meter, today) ||
            !BillFinancialHistory.valid(current, current.meter, today)) return null
        if (window.previousReading.toString() != previous.details.readingDate ||
            window.reading.toString() != current.details.readingDate) return null
        val category = when (current.details.classification) {
            "Protected" -> DomesticClass.PROTECTED
            "Unprotected" -> DomesticClass.UNPROTECTED
            else -> return null
        }
        val result = DomesticTariffEngine.scenario(TariffScenario(window, supply, category, current.details.units),
            catalog) as? TariffScenarioResult.Available ?: return null
        val modeled = result.scenario
        val difference = modeled.modelledBasePaisa?.let { Math.subtractExact(current.details.amount, it) }
        return HistoricalBaseComparison(current, modeled, difference)
    }
}

/** Fixed examples, not the owner's meter or a live forecast. Explicit assumed
 * classes and a supported historical ordinary-month fixture; no fixed load assumed. */
internal data class ReferenceEnergyComparison(val unitsHundredths: Long, val protectedPaisa: Long?, val unprotectedPaisa: Long)
internal object IescoReferenceExamples {
    fun examples(): List<ReferenceEnergyComparison> {
        val window = BillingWindow(LocalDate.of(2026, 10, 28), LocalDate.of(2026, 11, 28), true)
        val supply = ResidentialSupply(true, null, null)
        fun charge(units: Long, c: DomesticClass): Long? =
            (DomesticTariffEngine.scenario(TariffScenario(window, supply, c, units)) as?
                TariffScenarioResult.Available)?.scenario?.energyChargePaisa
        return listOf(17_000L, 20_000L, 20_100L).mapNotNull { units ->
            val unprotected = charge(units, DomesticClass.UNPROTECTED) ?: return@mapNotNull null
            ReferenceEnergyComparison(units, charge(units, DomesticClass.PROTECTED), unprotected)
        }
    }
}
