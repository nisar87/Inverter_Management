package pk.nisar.solarmaster.finance

import org.junit.Assert.*
import org.junit.Test
import pk.nisar.solarmaster.core.BillDetails
import pk.nisar.solarmaster.core.finance.*
import java.time.LocalDate
import java.time.YearMonth

class BillFinancialHistoryTest {
    private val today = LocalDate.of(2026, 12, 9)
    private fun row(date: String, units: Long = 17_000, amount: Long = 300_000,
                    meter: Int = 0, revision: Int = 1, classification: String = "Protected") =
        RecordedBill(meter, revision, BillDetails(date, units, amount, null, null, classification,
            -1_500, null, 0, null))

    @Test fun actualHistoryKeepsOnlyLatestRevisionAndDoesNotSumCredits() {
        val old = row("2026-11-28", amount = 300_000)
        val corrected = row("2026-11-28", units = 0, amount = -2_000, revision = 2)
        val previous = row("2026-10-28")
        val result = BillFinancialHistory.review(0, today, listOf(old, corrected, previous, corrected)) as RecordedBillHistory.Available
        assertEquals(2, result.confirmedReadingCount)
        assertEquals(listOf(corrected, previous), result.recent)
        assertEquals(0L, result.recent.first().details.units)
        assertEquals(-2_000L, result.recent.first().details.amount)
        assertNull(result.recent.first().details.taxes)
        assertEquals(0L, result.recent.first().details.fees)
    }

    @Test fun wrongMeterFutureMalformedAndConflictingRowsAreNotSummarized() {
        val base = row("2026-11-28")
        assertEquals(RecordedBillHistory.Unavailable(BillHistoryIssue.INVALID_RECORD),
            BillFinancialHistory.review(0, today, listOf(base, base.copy(meter = 1))))
        assertEquals(RecordedBillHistory.Unavailable(BillHistoryIssue.CONFLICTING_REVISIONS),
            BillFinancialHistory.review(0, today, listOf(base, base.copy(details = base.details.copy(amount = 1)))))
        for (invalid in listOf(row("2026-12-28"), row("bad"), row("2026-11-28", units = -1),
            row("2026-11-28", amount = Long.MIN_VALUE), base.copy(revision = 0)))
            assertEquals(RecordedBillHistory.Unavailable(BillHistoryIssue.INVALID_RECORD),
                BillFinancialHistory.review(0, today, listOf(invalid)))
    }

    @Test fun emptyAndBoundedHistory() {
        assertEquals(RecordedBillHistory.Empty, BillFinancialHistory.review(0, today, emptyList()))
        val rows = (1L..8L).map { n -> row(today.minusMonths(n).toString()) }
        val result = BillFinancialHistory.review(0, today, rows) as RecordedBillHistory.Available
        assertEquals(8, result.confirmedReadingCount)
        assertEquals(6, result.recent.size)
        assertEquals(RecordedBillHistory.Unavailable(BillHistoryIssue.TOO_MANY_RECORDS),
            BillFinancialHistory.review(0, today, List(101) { rows.first() }))
    }

    private val target = YearMonth.of(2026, 12)
    private val months = (6L downTo 1L).map { n ->
        val month = target.minusMonths(n)
        ConfirmedBillingMonth(month, "synthetic-account-generation", row(month.atDay(28).toString()), true)
    }

    private fun evidence(rows: List<ConfirmedBillingMonth> = months, account: String? = "synthetic-account-generation") =
        BillingHistoryEvidence.sixPriorMonths(0, account, target, today, rows)

    @Test fun checksSixConsecutiveConfirmedMonthsNotLegalProtectedStatus() {
        assertEquals(SixMonthEvidence.ALL_AT_OR_BELOW_200_KWH, evidence())
        val m = months.last()
        val over = m.copy(bill = m.bill.copy(revision = 2, details = m.bill.details.copy(units = 20_001)))
        assertEquals(SixMonthEvidence.ABOVE_200_KWH, evidence(months + over))
        val boundary = over.copy(bill = over.bill.copy(details = over.bill.details.copy(units = 20_000)))
        assertEquals(SixMonthEvidence.ALL_AT_OR_BELOW_200_KWH, evidence(months + boundary))
    }

    @Test fun missingMonthChangedAccountOrUnverifiedBillingTreatmentCannotQualify() {
        assertEquals(SixMonthEvidence.INSUFFICIENT, evidence(months.drop(1)))
        assertEquals(SixMonthEvidence.INSUFFICIENT, evidence(account = null))
        assertEquals(SixMonthEvidence.INSUFFICIENT, evidence(months.dropLast(1) +
            months.last().copy(accountEpoch = "different-account")))
        assertEquals(SixMonthEvidence.INSUFFICIENT, evidence(months.dropLast(1) +
            months.last().copy(normalMonthlyTreatmentConfirmed = false)))
        assertEquals(SixMonthEvidence.INSUFFICIENT, evidence(months.dropLast(1) +
            months.last().copy(bill = months.last().bill.copy(meter = 1))))
    }

    @Test fun conflictingMonthRevisionsAndDatesNeverCountAsHistory() {
        val m = months.last()
        assertEquals(SixMonthEvidence.CONTRADICTORY, evidence(months +
            m.copy(bill = m.bill.copy(details = m.bill.details.copy(amount = 1)))))
        assertEquals(SixMonthEvidence.CONTRADICTORY, evidence(months.dropLast(1) +
            m.copy(bill = m.bill.copy(details = m.bill.details.copy(readingDate = months.first().bill.details.readingDate)))))
    }

    @Test fun reconciliationUsesConfirmedWindowAndHistoricalClassWithoutInventingTaxes() {
        val previous = row("2026-10-28")
        val current = row("2026-11-28")
        val window = BillingWindow(LocalDate.parse(previous.details.readingDate), LocalDate.parse(current.details.readingDate), true)
        val supply = ResidentialSupply(true, 150, true)
        val c = BillBaseReconciliation.compare(previous, current, true, today, window, supply, IescoTariff2026.VERSION)!!
        assertEquals(300_000L, c.actual.details.amount)
        assertEquals(241_470L, c.base.modelledBasePaisa)
        assertEquals(58_530L, c.actualMinusBasePaisa)
        assertNull(c.actual.details.taxes)
        assertEquals(-1_500L, c.actual.details.fpa)
        assertEquals(0L, c.actual.details.fees)
        assertNull(BillBaseReconciliation.compare(previous, current, true, today, window,
            supply.copy(sanctionedLoadHundredthsKw = null), IescoTariff2026.VERSION)!!.actualMinusBasePaisa)
        assertNull(BillBaseReconciliation.compare(previous, current, false, today, window, supply, IescoTariff2026.VERSION))
        assertNull(BillBaseReconciliation.compare(previous.copy(meter = 1), current, true, today, window, supply, IescoTariff2026.VERSION))
        assertNull(BillBaseReconciliation.compare(previous, current.copy(details = current.details.copy(classification = "Unknown")),
            true, today, window, supply, IescoTariff2026.VERSION))
        assertNull(BillBaseReconciliation.compare(previous, current, true, today,
            window.copy(normalMonthlyTreatmentConfirmed = false), supply, IescoTariff2026.VERSION))
    }

    @Test fun lifelineHistoryNeedsTwelvePriorExplicitMonthsNotSix() {
        val twelve = (12L downTo 1L).map { n ->
            val month = target.minusMonths(n)
            ConfirmedBillingMonth(month, "synthetic-account-generation",
                row(month.atDay(28).toString(), units = 10_000), true)
        }
        fun check(rows: List<ConfirmedBillingMonth>) = BillingHistoryEvidence.twelvePriorMonths(
            0, "synthetic-account-generation", target, today, rows)
        assertEquals(TwelveMonthEvidence.ALL_AT_OR_BELOW_100_KWH, check(twelve))
        assertEquals(TwelveMonthEvidence.INSUFFICIENT, check(twelve.takeLast(6)))
        val last = twelve.last()
        val over = last.copy(bill = last.bill.copy(revision = 2,
            details = last.bill.details.copy(units = 10_001)))
        assertEquals(TwelveMonthEvidence.ABOVE_100_KWH, check(twelve + over))
        assertEquals(TwelveMonthEvidence.ALL_AT_OR_BELOW_100_KWH, check(twelve +
            over.copy(bill = over.bill.copy(revision = 3, details = over.bill.details.copy(units = 10_000)))))
        assertEquals(TwelveMonthEvidence.CONTRADICTORY, check(twelve +
            last.copy(bill = last.bill.copy(details = last.bill.details.copy(amount = 1)))))
        assertEquals(TwelveMonthEvidence.INSUFFICIENT, check(twelve.dropLast(1) +
            last.copy(accountEpoch = "other-generation")))
    }

    @Test fun historicalComparisonRequiresExplicitMatchingTariffVersion() {
        val previous = row("2026-10-28")
        val current = row("2026-11-28")
        val window = BillingWindow(LocalDate.parse(previous.details.readingDate),
            LocalDate.parse(current.details.readingDate), true)
        val supply = ResidentialSupply(true, 150, true)
        for (version in listOf(null, "", "other-schedule", " " + IescoTariff2026.VERSION))
            assertNull(BillBaseReconciliation.compare(previous, current, true, today, window, supply, version))
        assertNotNull(BillBaseReconciliation.compare(previous, current, true, today, window, supply,
            IescoTariff2026.VERSION))
        assertNull(BillBaseReconciliation.compare(previous, current, true, today, window, supply,
            IescoTariff2026.VERSION, TariffCatalog(emptyList())))
    }

    @Test fun referenceExamplesAreEnergyOnlyAndNeverPretend201IsProtected() {
        val r = IescoReferenceExamples.examples()
        assertEquals(listOf(17_000L, 20_000L, 20_100L), r.map { it.unitsHundredths })
        assertEquals(196_470L, r[0].protectedPaisa)
        assertEquals(491_470L, r[0].unprotectedPaisa)
        assertNull(r.last().protectedPaisa)
        assertEquals(665_310L, r.last().unprotectedPaisa)
    }
}
