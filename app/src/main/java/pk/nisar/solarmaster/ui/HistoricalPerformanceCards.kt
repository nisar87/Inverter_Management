package pk.nisar.solarmaster.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.ui.quality.EvidenceDisclosure
import pk.nisar.solarmaster.ui.quality.MeasuredEnergyTrend
import pk.nisar.solarmaster.data.HistoricalPerformanceRepository
import pk.nisar.solarmaster.data.DeviceLinkRepository
import pk.nisar.solarmaster.data.ProductAnalysis
import pk.nisar.solarmaster.data.Store

@Composable
internal fun ForecastAccuracyCard(summary: ForecastAccuracySummary?) {
    var details by remember { mutableStateOf(false) }
    GCard(Modifier.fillMaxWidth().padding(top=8.dp,bottom=8.dp)) {
        Text("How accurate are my forecasts?",color=C.text,fontSize=18.sp,fontWeight=FontWeight.SemiBold)
        if (summary==null) {
            Text("Awaiting an available forecast-accuracy snapshot.",color=C.dim,fontSize=T.cap)
            return@GCard
        }
        val tomorrow=summary.scores.firstOrNull { it.leadDays==1 && it.kind==ForecastKind.CALIBRATED }
        if(tomorrow==null || tomorrow.count<5) {
            Text("Learning from forecasts saved before the day begins.",color=C.dim,fontSize=T.cap)
            Text("${tomorrow?.count ?: 0} / 5 measured next-day comparisons",color=C.text,fontSize=T.cap)
        } else {
            Text("${tomorrow.maeLowKwh.f1()}–${tomorrow.maeHighKwh.f1()} kWh",color=C.solar,fontSize=26.sp,fontWeight=FontWeight.Bold)
            Text("Average absolute next-day error · ${tomorrow.count} comparisons",color=C.dim,fontSize=T.cap)
        }
        EvidenceDisclosure(details,"Accuracy details","Hide accuracy details"){details=!details}
        if(details) {
            RowItem("Saved forecast records","${summary.issued}")
            RowItem("Ended forecast records",summary.eligibleEnded.toString())
            RowItem("Awaiting adequate measurements","${summary?.excludedForCoverage ?: 0} ended records")
            summary?.scores?.forEach { s ->
                if(s.count>=5) {
                    val model=if(s.kind==ForecastKind.CALIBRATED) "Learned" else "Reference"
                    RowItem("$model · ${s.leadDays}d ahead",
                        "${s.maeLowKwh.f1()}–${s.maeHighKwh.f1()} kWh",
                        "${s.count} comparisons · lowest coverage ${s.lowestCoveragePct.f1()}%")
                    if(s.kind==ForecastKind.CALIBRATED)
                        Text("Planning range: ${s.inside} inside · ${s.outside} outside · ${s.ambiguous} uncertain",
                            color=C.dim,fontSize=T.cap)
                }
            }
            Text("First issued estimates are retained separately for each lead time. Historical weather fit is not counted. At least 99% observed coverage and no long gap are required. The error range allows for unmeasured energy using a stated plausible PV limit (150% of panel rating), not an exact missing-energy measurement.",
                color=C.dim,fontSize=T.cap)
            Text("Local ledger; installation-bound history, server timestamps and shared snapshots are pending integration. Forecast errors can reflect load and battery curtailment as well as weather.",
                color=C.dim,fontSize=T.cap)
        }
    }
}

@Composable
internal fun HistoricalPerformanceCard() {
    if(Demo.on) return
    var summary by remember { mutableStateOf<PerformanceSummary?>(null) }
    var loading by remember { mutableStateOf(true) }
    var expanded by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    val link by DeviceLinkRepository.state.collectAsState()
    val version by Store.version.collectAsState()
    val eligible=remember(link,version,refresh) { ProductAnalysis.allowed() }
    LaunchedEffect(refresh,eligible) {
        loading=eligible
        summary=if(eligible) withContext(Dispatchers.IO) { HistoricalPerformanceRepository.refresh() } else null
        loading=false
    }
    Section("Measured energy")
    GCard(Modifier.fillMaxWidth().padding(bottom=8.dp)) {
        Text("Last 30 completed days",color=C.text,fontWeight=FontWeight.SemiBold)
        val s=summary.takeIf { eligible }
        if(loading) LinearProgressIndicator(modifier=Modifier.fillMaxWidth())
        if(s==null) Text(if(loading) "Analyzing saved minute data…" else "No local analysis available. Linked secondary phones will receive the master's shared results after synchronization integration.",color=C.dim,fontSize=T.cap)
        else MeasuredHistoryEvidence(s,expanded){expanded=!expanded}
        OutlinedButton(onClick={refresh++},enabled=!loading && eligible) { Text("Refresh measured history") }
    }
}

/** Pure presentation of the existing qualified summary. No analysis, history
 * refresh or authority decisions are made here. */
@Composable
internal fun MeasuredHistoryEvidence(s:PerformanceSummary,expanded:Boolean,onToggle:()->Unit) {
    Text("${s.from} – ${s.through}",color=C.dim,fontSize=T.cap)
    ObservedEnergy("Solar generated",s.solar)
    ObservedEnergy("Inverter-output demand",s.output)
    ObservedEnergy("Battery charged (DC)",s.batteryCharge)
    ObservedEnergy("Battery discharged (DC)",s.batteryDischarge)
    Text("These are separate energy flows, not amounts to add together. Grid import and external appliances are not inferred from inverter demand.",color=C.dim,fontSize=T.cap)
    EvidenceDisclosure(expanded,"Measured details","Hide measured details",onToggle)
    if(expanded) {
        MeasuredEnergyTrend(s)
        RowItem("Highest observed solar",s.peakSolarW?.let{"${it.f0()} W"} ?: "Unknown")
        RowItem("Highest observed demand",s.peakOutputW?.let{"${it.f0()} W"} ?: "Unknown")
        RowItem("Lowest observed battery voltage",s.minBatteryV?.let{"${it.f1()} V"} ?: "Unknown")
        s.days.asReversed().filter { it.solar.kwh!=null || it.output.kwh!=null || it.batteryCharge.kwh!=null }.forEach { d ->
            key(d.date) {
                HorizontalDivider(Modifier.padding(vertical=5.dp))
                Text(d.date.toString(),fontWeight=FontWeight.SemiBold,color=C.text)
                ObservedEnergy("Solar",d.solar)
                ObservedEnergy("Inverter demand",d.output)
            }
        }
    }
    Text("Only observed adjacent intervals are integrated. Missing periods are not counted as zero. Saved legacy telemetry is not yet installation-bound.",color=C.dim,fontSize=T.cap)
}

@Composable
private fun ObservedEnergy(label: String, v: EnergyObservation) {
    RowItem(label,v.kwh?.let{"${it.f1()} kWh"} ?: "Unavailable",
        if(v.kwh==null) "No valid intervals" else "${v.coveragePct.f1()}% observed coverage" + if(v.complete) "" else " · partial total")
}
