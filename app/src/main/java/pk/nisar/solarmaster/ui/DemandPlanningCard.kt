package pk.nisar.solarmaster.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import pk.nisar.solarmaster.core.*
import java.time.format.DateTimeFormatter

@Composable
internal fun DemandPlanningCard(demand: DemandDayForecast?, solar: SolarDemandComparison?) {
    var details by remember { mutableStateOf(false) }
    GCard(Modifier.fillMaxWidth().padding(vertical=8.dp)) {
        Text("Tomorrow's energy demand",color=C.text,fontSize=18.sp,fontWeight=FontWeight.SemiBold)
        val p=demand?.profile
        if(p==null) {
            Text("Learning from at least seven sufficiently complete historical days. No demand estimate yet.",color=C.dim,fontSize=T.cap)
            return@GCard
        }
        Text("${p.daily.typicalKwh.f1()} kWh",color=C.load,fontSize=26.sp,fontWeight=FontWeight.Bold)
        Text("Typical inverter-output demand · ${p.daily.lowKwh.f1()}–${p.daily.highKwh.f1()} kWh historical planning range",
            color=C.text,fontSize=T.cap)
        Text("${p.qualifiedDays} qualified days · lowest coverage ${p.lowestCoveragePct.f0()}%",color=C.dim,fontSize=T.cap)
        val max=maxOf(0.01,p.hours.maxOf { it.typicalKwh },solar?.hours?.maxOf { it.typicalSolarAcKwh } ?: 0.0)
        Canvas(Modifier.fillMaxWidth().height(98.dp).padding(top=8.dp).semantics {
            contentDescription="Hourly typical inverter energy demand" + if(solar!=null) " compared with an illustrative direct solar scenario" else ""
        }) {
            val slot=size.width/24
            p.hours.forEachIndexed { i,h ->
                val load=(h.typicalKwh/max*size.height).toFloat()
                val sun=(solar?.hours?.get(i)?.typicalSolarAcKwh?.div(max)?.times(size.height)?.toFloat()) ?: 0f
                drawRect(C.load.copy(alpha=0.9f),Offset(i*slot+slot*0.10f,size.height-load),Size(slot*0.38f,load))
                if(sun>0f) drawRect(C.solar,Offset(i*slot+slot*0.52f,size.height-sun),Size(slot*0.38f,sun))
            }
        }
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
            listOf("00:00","06:00","12:00","18:00","24:00").forEach { Text(it,color=C.dim,fontSize=10.sp) }
        }
        Row(horizontalArrangement=Arrangement.spacedBy(12.dp)) {
            Text("Demand",color=C.load,fontSize=T.cap,fontWeight=FontWeight.SemiBold)
            if(solar!=null) Text("Solar scenario",color=C.solar,fontSize=T.cap,fontWeight=FontWeight.SemiBold)
        }
        if(solar!=null) {
            RowItem("Direct solar scenario gap","${solar.directSolarGapKwh.f1()} kWh",
                "Additional energy from storage or supply in this illustrative hourly comparison")
            Text("Not predicted grid import. Assumes 90% PV-to-AC conversion and no battery energy shifted between hours; excludes grid-only appliances and losses other than this assumption.",
                color=C.dim,fontSize=T.cap)
        } else Text("A fresh, learned solar estimate and complete hourly weather are needed for the comparison.",color=C.dim,fontSize=T.cap)
        TextButton(onClick={details=!details}) { Text(if(details) "Hide demand evidence" else "Demand evidence") }
        if(details) {
            val fmt=DateTimeFormatter.ofPattern("HH:mm")
            if(p.validationDays>=3 && p.validationMaeKwh!=null)
                RowItem("Retrospective validation", "${p.validationMaeKwh.f1()} kWh MAE",
                    "${p.validationDays} fully measured later days, earlier-day training; not future forecast accuracy")
            else Text("Not enough complete held-out days for a useful validation estimate.",color=C.dim,fontSize=T.cap)
            p.hours.forEachIndexed { i,b ->
                val start=demand.date.atStartOfDay().plusHours(i.toLong())
                RowItem(start.format(fmt)+" – "+start.plusHours(1).format(fmt),"${b.typicalKwh.f1()} kWh",
                    "${b.lowKwh.f1()}–${b.highKwh.f1()} kWh historical scenario" +
                    (solar?.hours?.get(i)?.let { " · ${it.typicalSolarAcKwh.f1()} kWh direct solar scenario" } ?: ""))
            }
            Text("Per-hour typical values and daily percentiles are independent summaries. Small gaps widen the historical scenarios; missing data are never measured zero. Saved legacy history is not yet installation-bound. Actual meter budget and battery readiness are separate; no switching recommendation is derived here.",color=C.dim,fontSize=T.cap)
        }
    }
}
