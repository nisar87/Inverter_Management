package pk.nisar.solarmaster.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.*
import pk.nisar.solarmaster.ui.quality.EvidenceDisclosure
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Locale

@Composable
internal fun PeriodicHealthReportHistory(){
    if(Demo.on)return
    val ctx=LocalContext.current
    val link by DeviceLinkRepository.state.collectAsState()
    val version by Store.version.collectAsState()
    val reportVersion by LocalHealthReportRepository.version.collectAsState()
    var now by remember{mutableLongStateOf(System.currentTimeMillis())}
    var snapshot by remember{mutableStateOf<LocalReportSnapshot?>(null)}
    LaunchedEffect(Unit){while(true){now=System.currentTimeMillis();kotlinx.coroutines.delay(15_000)}}
    val allowed=remember(link,version,now){ProductAnalysis.allowed()}
    val key=remember(version,now){HistoricalPerformanceRepository.reviewKey(now)}
    LaunchedEffect(allowed,key,reportVersion){
        snapshot=null
        if(allowed)snapshot=withContext(Dispatchers.IO){LocalHealthReportRepository.list(ctx)}
    }
    val reports=if(allowed) LocalHealthReportRepository.current(snapshot,now)?.reports else null
    Section("Periodic installation reports")
    GCard(Modifier.fillMaxWidth().padding(bottom=8.dp)){
        Text("Weekly and monthly summaries",color=C.text,fontWeight=FontWeight.SemiBold)
        Text("Generated locally after completed calendar periods, without paid AI.",color=C.dim,fontSize=T.cap)
        if(!allowed)Text("Awaiting shared reports from the master phone.",color=C.dim,fontSize=T.cap)
        else{
            SwitchItem("Quiet report notifications","Optional low-priority reminder when a new report is saved.",
                Store.b("local_health_report_notify",false)){Store.set("local_health_report_notify",it)}
            if(reports==null)Text("Report storage or current authority unavailable.",color=C.dim,fontSize=T.cap)
            else if(reports.isEmpty())Text("Waiting for the next scheduled review of a completed period.",color=C.dim,fontSize=T.cap)
            else reports.forEach{report->
                key(report.window.key) {
                    HorizontalDivider(Modifier.padding(vertical=12.dp))
                    SavedHealthReport(report)
                }
            }
        }
        Text("Reports retain the first issued evidence, including missing data. They are not a safety certification, bill estimate or control instruction.",color=C.dim,fontSize=T.cap)
    }
}

@Composable
internal fun SavedHealthReport(report:PeriodicHealthReport){
    var details by remember(report.window.key){mutableStateOf(false)}
    val w=report.window
    val p=report.period
    Text(if(w.kind==HealthReportKind.WEEKLY)"Weekly review" else "Monthly review",
        color=C.text,fontSize=T.title,fontWeight=FontWeight.SemiBold,
        modifier=Modifier.semantics { heading() })
    Text("${w.from} – ${w.through}",color=C.dim,fontSize=T.cap)
    fun reading(e:ReviewEnergy)=e.observedKwh?.let{"${it.f1()} kWh"} ?: "Unavailable"
    fun coverage(e:ReviewEnergy)="${e.coveragePct.f1()}% observed"+if(e.coveredMinutes==e.expectedMinutes)"" else " · subtotal"
    RowItem("Solar harvested",reading(p.solar),coverage(p.solar))
    RowItem("Inverter demand",reading(p.output),coverage(p.output))
    report.attention.forEach{cue->
        Text(when(cue){
            ReportAttention.COVERAGE->"Monitoring coverage needs review."
            ReportAttention.HIGH_DEMAND->"Repeated higher demand in the final seven days."
            ReportAttention.LOWER_SOLAR->"Repeated lower weather-matched harvested yield."
            ReportAttention.LIMITED_COMPARISONS->"Limited comparable evidence."
        },color=if(cue==ReportAttention.LIMITED_COMPARISONS)C.dim else C.warn,fontSize=T.cap)
    }
    if(report.attention.isEmpty())Text("No repeated deviation identified in available comparisons.",color=C.dim,fontSize=T.cap)
    EvidenceDisclosure(details,"Report evidence","Hide report evidence"){details=!details}
    if(details){
        val at=Instant.ofEpochMilli(report.issuedAt).atZone(MeterAccounting.zone)
            .format(DateTimeFormatter.ofPattern("d MMM yyyy HH:mm",Locale.ENGLISH))
        RowItem("Issued",at)
        RowItem("Complete solar days","${p.solar.completeDays} / ${p.solar.expectedDays}")
        RowItem("Complete demand days","${p.output.completeDays} / ${p.output.expectedDays}")
        RowItem("Battery DC charge",reading(p.charge),coverage(p.charge))
        RowItem("Battery DC discharge",reading(p.discharge),coverage(p.discharge))
        RowItem("Demand above reference","${report.demandHigher} / ${report.demandChecked}",
            "Compared days in final seven local dates")
        RowItem("Lower matched solar yield","${report.solarLower} / ${report.solarChecked}",
            report.solarThrough?.let{"Seven-day window ending $it"} ?: "No eligible complete weather window")
        Text("Only qualified live v3 intervals. No whole-house import, battery-health percentage or financial savings inferred. Matched yield is not a direct fault or soiling measurement. Unrecorded configuration changes and legacy installation identity remain limitations.",color=C.dim,fontSize=T.cap)
    }
}
