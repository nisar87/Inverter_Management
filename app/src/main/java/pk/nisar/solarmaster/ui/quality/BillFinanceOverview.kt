package pk.nisar.solarmaster.ui.quality

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import pk.nisar.solarmaster.core.BillInput
import pk.nisar.solarmaster.core.SharedFinanceEnvelope
import pk.nisar.solarmaster.core.FinanceScenario
import pk.nisar.solarmaster.core.finance.*
import pk.nisar.solarmaster.ui.*
import java.math.BigDecimal
import java.text.NumberFormat
import java.util.Locale

internal fun financePkr(paisa: Long): String = "PKR " + NumberFormat.getNumberInstance(Locale.ENGLISH).apply {
    minimumFractionDigits = 2
    maximumFractionDigits = 2
}.format(BigDecimal.valueOf(paisa, 2))

private fun units(value: Long) = BillInput.display(value) + " kWh"

/** Pure presentation; no repository, timer, provider call or calculation of another meter.
 * Linked phones await a validated shared result; a local ledger must not be treated as authority. */
@Composable
internal fun BillFinanceOverview(history: RecordedBillHistory?, projection: MeterBillProjectionResult?,
                                 reference: List<ReferenceEnergyComparison> = emptyList(), sharedPending: Boolean = false,
                                 reconciliation: HistoricalBaseComparison? = null,
                                 sharedProjection: SharedFinanceEnvelope? = null) {
    var historyDetails by rememberSaveable { mutableStateOf(false) }
    var referenceDetails by rememberSaveable { mutableStateOf(false) }
    GCard(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Text("Electricity costs", color = C.text, fontSize = T.title, fontWeight = FontWeight.Bold)
        if (sharedPending) {
            if(sharedProjection==null)Text("Awaiting the master's shared financial evidence.", color = C.dim, fontSize = T.body)
            else SharedBillForecastContent(sharedProjection)
            return@GCard
        }
        if (history is RecordedBillHistory.Available && history.recent.isNotEmpty()) {
            val last = history.recent.first().details
            Spacer(Modifier.height(10.dp))
            Text("Latest confirmed bill", color = C.dim, fontSize = T.cap)
            Text(financePkr(last.amount), color = C.text, fontSize = 26.sp, fontWeight = FontWeight.Bold)
            Text(units(last.units) + " · reading " + last.readingDate, color = C.dim, fontSize = T.body)
            Text("Actual billed classification: " + last.classification, color = C.dim, fontSize = T.cap)
            TextButton(onClick = { historyDetails = !historyDetails }) {
                Text(if (historyDetails) "Hide recorded bill evidence" else "Recorded bill evidence")
            }
            if (historyDetails) {
                RowItem("Fuel price adjustment", last.fpa?.let(::financePkr) ?: "Not recorded")
                RowItem("Taxes", last.taxes?.let(::financePkr) ?: "Not recorded")
                RowItem("Fees", last.fees?.let(::financePkr) ?: "Not recorded")
                RowItem("Subsidy", last.subsidy?.let(::financePkr) ?: "Not recorded")
                // Never attach a stale comparison to a corrected or different bill.
                // The caller also owns the current identity/authority gate.
                if (reconciliation?.actual == history.recent.first()) {
                    HistoricalBillComparison(reconciliation)
                }
                Text("Recent confirmed reading dates", color = C.text, fontWeight = FontWeight.SemiBold)
                history.recent.forEach { row ->
                    RowItem(row.details.readingDate, financePkr(row.details.amount),
                        units(row.details.units) + " · " + row.details.classification)
                }
                Text("Latest revision only for each reading date. Reading dates do not establish consecutive billing months or protected eligibility. Recorded components may overlap; they are not added to the actual amount.", color = C.dim, fontSize = T.cap)
            }
        } else {
            Text(when (history) {
                null -> "Loading confirmed bills."
                RecordedBillHistory.Empty -> "No confirmed bill history."
                else -> "Confirmed history needs review before a cost summary is available."
            }, color = C.dim, fontSize = T.body)
        }
        HorizontalDivider(Modifier.padding(vertical = 12.dp), color = C.line)
        BillForecastContent(projection)
        if (reference.isNotEmpty()) {
            TextButton(onClick = { referenceDetails = !referenceDetails }) {
                Text(if (referenceDetails) "Hide tariff examples" else "Tariff examples")
            }
            if (referenceDetails) {
                Text("Reference examples · energy charge only", color = C.text, fontWeight = FontWeight.SemiBold)
                Text("Ordinary non-ToU residential supply, February 2026 IESCO schedule. These are hypothetical classifications and usage amounts, not your predicted bill.", color = C.dim, fontSize = T.cap)
                reference.forEach { r ->
                    HorizontalDivider(Modifier.padding(vertical = 7.dp), color = C.line)
                    Text(units(r.unitsHundredths), color = C.text, fontWeight = FontWeight.SemiBold)
                    RowItem("Protected scenario", r.protectedPaisa?.let(::financePkr) ?: "Not applicable")
                    RowItem("Unprotected scenario", financePkr(r.unprotectedPaisa))
                }
                Text("Excludes fixed charges, FPA, quarterly adjustments, taxes, fees and other bill adjustments. 170 kWh is an operational target, not a tariff category. Staying at or below 200 kWh does not alone establish protected status.", color = C.dim, fontSize = T.cap)
                Text("Source: IESCO tariff guide · S.R.O. 279(I)/2026. Reviewed 9 Dec 2026.", color = C.dim, fontSize = T.cap)
            }
        }
    }
}

// Only an already-qualified comparison of the same recorded revision reaches this leaf.
@Composable
private fun HistoricalBillComparison(comparison: HistoricalBaseComparison) {
    val base = comparison.base
    HorizontalDivider(Modifier.padding(vertical = 8.dp), color = C.line)
    Text("Historical base-charge comparison", color = C.text, fontWeight = FontWeight.SemiBold)
    RowItem("Confirmed billed amount", financePkr(comparison.actual.details.amount))
    RowItem("Modeled energy charge", financePkr(base.energyChargePaisa))
    RowItem("Modeled fixed charge", base.fixedChargePaisa?.let(::financePkr) ?: "Not established")
    RowItem("Modeled base charges", base.modelledBasePaisa?.let(::financePkr) ?: "Not established")
    RowItem("Actual minus modeled base", comparison.actualMinusBasePaisa?.let(::financePkr) ?: "Not established")
    Text("Difference includes unmodeled adjustments and possible model error; it is not a billing discrepancy.",
        color = C.dim, fontSize = T.cap)
    Text("Tariff: " + base.version + " · reading " + base.window.reading, color = C.dim, fontSize = T.cap)
}

@Composable
private fun BillForecastContent(result: MeterBillProjectionResult?) {
    Text("Bill forecast", color = C.text, fontSize = T.body, fontWeight = FontWeight.SemiBold)
    when (result) {
        is MeterBillProjectionResult.Available -> {
            val p = result.value
            val typical = p.typical
            val fullBase = listOf(p.low, typical, p.high).all { it.modelledBasePaisa != null }
            fun amount(c: BaseChargeScenario) = if (fullBase) c.modelledBasePaisa!! else c.energyChargePaisa
            Text(financePkr(amount(typical)), color = C.grid, fontSize = 24.sp, fontWeight = FontWeight.Bold)
            Text(if (fullBase) "Typical modeled base charges" else "Typical modeled energy charge only",
                color = C.dim, fontSize = T.cap)
            Text(financePkr(amount(p.low)) + " – " + financePkr(amount(p.high)) + " · conditional scenario range",
                color = C.text, fontSize = T.body)
            RowItem("Projected billed energy", units(typical.unitsHundredths),
                units(p.low.unitsHundredths) + " – " + units(p.high.unitsHundredths))
            RowItem("Energy charge", financePkr(typical.energyChargePaisa))
            RowItem("Fixed charge", typical.fixedChargePaisa?.let(::financePkr) ?: "Not established")
            typical.minimumMonthlyPaisa?.let { RowItem("Minimum monthly charge", financePkr(it)) }
            Text("Meter " + (p.meter + 1) + " · " + typical.window.previousReading + " – " + typical.window.reading,
                color = C.dim, fontSize = T.cap)
            Text("Assumed classification: " + typical.assumedClass.name.lowercase().replaceFirstChar { it.uppercase() } +
                " · " + p.qualifiedDays + " qualified historical days", color = C.dim, fontSize = T.cap)
            Text("Conditional on the current physical meter remaining in use, ordinary monthly treatment and unchanged tariff rates. This is not total payable; fuel/quarterly adjustments, taxes, fees, arrears and other adjustments are not forecast.",
                color = C.dim, fontSize = T.cap)
            Text("Tariff: " + typical.version + " · verified " + typical.verifiedOn, color = C.dim, fontSize = T.cap)
        }
        is MeterBillProjectionResult.Unavailable -> {
            Text("Forecast unavailable", color = C.warn, fontWeight = FontWeight.Medium)
            Text(when (result.reason) {
                ProjectionUnavailable.METER_NOT_CONFIRMED_ACTIVE -> "A confirmed active physical meter is required."
                ProjectionUnavailable.SOURCE_OR_METER_IDENTITY_UNKNOWN -> "The meter and measurement source must be confirmed."
                ProjectionUnavailable.STALE_COUNTER -> "A fresh counter reading is required."
                ProjectionUnavailable.BILLING_USAGE_INCOMPLETE_OR_UNCERTAIN -> "Current billing usage is incomplete or cannot be assigned to this meter."
                ProjectionUnavailable.FORECAST_UNAVAILABLE_OR_STALE -> "More qualified, fresh historical evidence is needed."
                ProjectionUnavailable.BILLING_WINDOW_UNCONFIRMED -> "The actual ordinary billing window is not confirmed."
                ProjectionUnavailable.FORECAST_WINDOW_MISMATCH -> "The estimated and confirmed billing windows do not agree."
                ProjectionUnavailable.INVALID_RANGE -> "The usage scenario range is invalid."
                ProjectionUnavailable.TARIFF_ASSUMPTIONS_UNKNOWN -> "The applicable residential tariff and classification assumptions are not established."
                ProjectionUnavailable.TARIFF_VERSION_MISMATCH -> "The confirmed tariff version does not match the supported schedule for this billing period."
                ProjectionUnavailable.TARIFF_NOT_APPLICABLE_TO_FULL_RANGE -> pk.nisar.solarmaster.core.finance.TariffRenewal.message(
                    pk.nisar.solarmaster.core.MeterAccounting.date(System.currentTimeMillis()))
                    ?: "The full usage range is not supported by the assumed tariff or billing period."
            }, color = C.dim, fontSize = T.cap)
        }
        null -> {
            Text("Forecast unavailable", color = C.warn, fontWeight = FontWeight.Medium)
            Text("Needs a confirmed billing window, tariff and meter-specific usage evidence. A calendar estimate or prior bill alone cannot predict the amount payable.", color = C.dim, fontSize = T.cap)
        }
    }
}


/** Only a current server receipt is supplied by the linked-screen host.
 * This leaf does not reconstruct a tariff, expose an epoch or price a second
 * meter. Unknown fixed charges remain unknown, never zero. */
@Composable
private fun SharedBillForecastContent(s:SharedFinanceEnvelope){
    val p=s.projection
    val f=s.fence
    val fullBase=listOf(p.low,p.typical,p.high).all{it.modelledBasePaisa!=null}
    fun amount(v:FinanceScenario)=if(fullBase)v.modelledBasePaisa!! else v.energyChargePaisa
    Text("Shared bill forecast",color=C.text,fontSize=T.body,fontWeight=FontWeight.SemiBold)
    Text(financePkr(amount(p.typical)),color=C.grid,fontSize=24.sp,fontWeight=FontWeight.Bold)
    Text(if(fullBase)"Typical modeled base charges" else "Typical modeled energy charge only",
        color=C.dim,fontSize=T.cap)
    Text(financePkr(amount(p.low))+" – "+financePkr(amount(p.high))+" · conditional scenario range",
        color=C.text,fontSize=T.body)
    RowItem("Projected billed energy",units(p.typical.unitsHundredths),
        units(p.low.unitsHundredths)+" – "+units(p.high.unitsHundredths))
    RowItem("Energy charge",financePkr(p.typical.energyChargePaisa))
    RowItem("Fixed charge",p.typical.fixedChargePaisa?.let(::financePkr) ?: "Not established")
    p.typical.minimumMonthlyPaisa?.let{RowItem("Minimum monthly charge",financePkr(it))}
    Text("Meter "+(f.meter+1)+" · "+f.billReading+" – "+f.reading,color=C.dim,fontSize=T.cap)
    Text("Assumed classification: "+f.assumedClass.name.lowercase().replaceFirstChar{it.uppercase()}+
        " · "+p.qualifiedDays+" qualified historical days",color=C.dim,fontSize=T.cap)
    Text("Last verified shared estimate · current meter stays selected. Based on qualified historical usage, not a weather-adjusted price.",
        color=C.dim,fontSize=T.cap)
    Text("Not total payable: fuel and quarterly adjustments, taxes, fees, arrears and other bill adjustments are not forecast.",
        color=C.dim,fontSize=T.cap)
    Text("Tariff: "+f.tariffVersion,color=C.dim,fontSize=T.cap)
}
