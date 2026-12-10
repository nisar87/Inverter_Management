package pk.nisar.solarmaster.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.*

/** Replaces unqualified legacy battery-health, partial-day and outage estimates.
 * No new background worker: refresh on screen entry and every five minutes while
 * visible. Reuses measured-history cache; never generates advice on a secondary. */
@Composable
fun InsightsCard(){
    if(Demo.on)return
    val link by DeviceLinkRepository.state.collectAsState()
    val version by Store.version.collectAsState()
    var now by remember{mutableLongStateOf(System.currentTimeMillis())}
    var snapshot by remember{mutableStateOf<InstallationReviewSnapshot?>(null)}
    var busy by remember{mutableStateOf(false)}
    var request by remember{mutableIntStateOf(0)}
    val eligible=remember(link,version,now){ProductAnalysis.allowed()}
    val key=remember(version,now){HistoricalPerformanceRepository.reviewKey(now)}
    LaunchedEffect(Unit){while(true){now=System.currentTimeMillis();delay(15_000)}}
    LaunchedEffect(eligible,key,request){
        snapshot=null
        if(!eligible){busy=false;return@LaunchedEffect}
        while(true){
            busy=true
            try{
                snapshot=withContext(Dispatchers.IO){HistoricalPerformanceRepository.review()}
                now=System.currentTimeMillis()
            }finally{busy=false}
            delay(5*60_000L)
        }
    }
    val review=if(eligible) HistoricalPerformanceRepository.currentReview(snapshot,now) else null
    Section("Installation review")
    InstallationReviewCard(review,busy,eligible){request++}
    PeriodicHealthReportHistory()
    AiCard()
}

@Composable
internal fun InstallationReviewCard(review:InstallationReview?,busy:Boolean=false,eligible:Boolean=true,
    onRefresh:()->Unit={}){
    var details by remember{mutableStateOf(false)}
    var monthly by remember{mutableStateOf(false)}
    GCard(Modifier.fillMaxWidth().padding(bottom=8.dp)){
        Text("Energy and maintenance signals",color=C.text,fontSize=18.sp,fontWeight=FontWeight.SemiBold)
        if(busy)LinearProgressIndicator(modifier=Modifier.fillMaxWidth())
        if(review==null){
            Text(when{
                !eligible->"Awaiting the master's installation review."
                busy->"Reviewing verified measurements…"
                else->"Measured review unavailable. No condition assessment yet."
            },color=C.dim,fontSize=T.cap)
        }else{
            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)){
                if(!monthly) Button(onClick={monthly=false},modifier=Modifier.weight(1f),contentPadding=PaddingValues(horizontal=8.dp,vertical=10.dp)){Text("7 days")}
                else OutlinedButton(onClick={monthly=false},modifier=Modifier.weight(1f),contentPadding=PaddingValues(horizontal=8.dp,vertical=10.dp)){Text("7 days")}
                if(monthly) Button(onClick={monthly=true},modifier=Modifier.weight(1f),contentPadding=PaddingValues(horizontal=8.dp,vertical=10.dp)){Text("30 days")}
                else OutlinedButton(onClick={monthly=true},modifier=Modifier.weight(1f),contentPadding=PaddingValues(horizontal=8.dp,vertical=10.dp)){Text("30 days")}
            }
            val period=if(monthly)review.month else review.week
            Text("${period.from} – ${period.through} · completed local dates",color=C.dim,fontSize=T.cap)
            ReviewEnergyRow("Solar harvested",period.solar)
            ReviewEnergyRow("Inverter demand",period.output)
            val incomplete=period.solar.coveragePct<95.0 || period.output.coveragePct<95.0
            HorizontalDivider(Modifier.padding(vertical=8.dp))
            if(incomplete){
                Text("Measurement coverage needs attention",color=C.warn,fontWeight=FontWeight.SemiBold)
                Text("Check the inverter connection and background monitoring. Missing intervals are not zero.",color=C.dim,fontSize=T.cap)
            }
            if(review.demand.repeated){
                Text("Repeated higher inverter demand",color=C.warn,fontWeight=FontWeight.SemiBold,
                    modifier=Modifier.padding(top=6.dp))
                Text("${review.demand.examples.size} of ${review.demand.checkedDays} comparable recent days were at least 30% and 1 kWh above earlier same-weekday demand. Review appliance use in Energy → Loads.",color=C.text,fontSize=T.cap)
            }
            if(review.solar.repeated){
                Text("Repeated lower weather-matched solar yield",color=C.warn,fontWeight=FontWeight.SemiBold,
                    modifier=Modifier.padding(top=6.dp))
                Text("${review.solar.examples.size} of ${review.solar.checkedDays} compared dates show lower harvested yield. Review shading, recorded maintenance and curtailment; arrange a safe inspection if needed.",color=C.text,fontSize=T.cap)
            }
            if(!review.demand.repeated && !review.solar.repeated)
                Text("No repeated deviation identified in the available comparisons.",color=C.dim,fontSize=T.cap)
            Text("Demand: ${review.demand.checkedDays} comparable dates · solar: ${review.solar.checkedDays} comparable dates",
                color=C.dim,fontSize=T.cap)
            Text("Not a health certification or fault diagnosis. Limited evidence may hide problems.",color=C.dim,fontSize=T.cap)
            TextButton(onClick={details=!details}){Text(if(details)"Hide review evidence" else "Review evidence")}
            if(details){
                ReviewEnergyRow("Battery DC charge",period.charge)
                ReviewEnergyRow("Battery DC discharge",period.discharge)
                if(!monthly){
                    ReviewEnergyRow("Previous seven days · solar",review.previousWeek.solar)
                    ReviewEnergyRow("Previous seven days · demand",review.previousWeek.output)
                    fun change(a:ReviewEnergy,b:ReviewEnergy):String?{
                        val x=a.observedKwh ?:return null;val y=b.observedKwh ?:return null
                        if(a.completeDays!=a.expectedDays || b.completeDays!=b.expectedDays)return null
                        return (x-y).let{(if(it>0)"+" else "")+it.f1()+" kWh"}
                    }
                    change(period.solar,review.previousWeek.solar)?.let{RowItem("Complete-week solar change",it)}
                    change(period.output,review.previousWeek.output)?.let{RowItem("Complete-week demand change",it)}
                }
                review.demand.examples.forEach{e->
                    RowItem(e.date.toString(),"${e.observed.f1()} / ${e.reference.f1()} kWh",
                        "Observed / median of ${e.referenceDays} earlier same-weekday dates")
                }
                review.latestWeather?.let{RowItem("Latest comparable archive weather",it.toString())}
                review.solar.examples.forEach{e->
                    RowItem(e.date.toString(),"${(e.observed*100).f0()}% / ${(e.reference*100).f0()}%",
                        "Normalized harvested yield / median of ${e.referenceDays} comparable dates")
                }
                Text("Only verified live v3 intervals are included, within known configuration dates. Partial totals are observed subtotals. Solar uses horizontal irradiation, similar outdoor temperature, inverter demand and battery throughput, not a direct soiling or efficiency test. The archive can lag by seven days. Unrecorded equipment/setting changes and load or curtailment may explain deviations. Legacy telemetry is not yet bound to a verified installation.",color=C.dim,fontSize=T.cap)
                Text("Grid import belongs to the Tuya counter; actual meter allowances remain in Meters. Use the Battery page for anchored backup and comparable cycle evidence, and Activity for recorded events. No control setting or maintenance schedule is changed.",color=C.dim,fontSize=T.cap)
            }
        }
        OutlinedButton(onClick=onRefresh,enabled=eligible && !busy){Text("Refresh review")}
    }
}

@Composable
private fun ReviewEnergyRow(label:String,energy:ReviewEnergy){
    val kwh=energy.observedKwh
    RowItem(label,kwh?.let{"${it.f1()} kWh"} ?: "Unavailable",
        if(kwh==null)"No qualified observed intervals"
        else "${energy.coveragePct.f1()}% coverage · ${energy.completeDays}/${energy.expectedDays} complete days"+
            if(energy.coveredMinutes==energy.expectedMinutes)"" else " · observed subtotal")
}
