package pk.nisar.solarmaster.ui

import androidx.compose.ui.draw.drawWithCache
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.ui.quality.*
import java.time.format.DateTimeFormatter

private val planningHourFormat = DateTimeFormatter.ofPattern("HH:mm")

/** A compact planning hint, then a chart and optional exact hourly breakdown. */
@Composable
internal fun SolarPlanningCard(plan: SolarDayPlan?, fresh: Boolean) {
    var expanded by remember { mutableStateOf(false) }
    GCard(Modifier.fillMaxWidth().padding(vertical=8.dp).testTag("planning-solar-card")) {
        Text("Tomorrow's solar window",color=C.text,fontSize=18.sp,fontWeight=FontWeight.SemiBold)
        if (!fresh) {
            Text("Refresh the forecast before planning appliance use.",color=C.dim,fontSize=T.cap)
            return@GCard
        }
        if (plan == null) {
            Text("Hourly forecast incomplete or inconsistent. No productive window is estimated.",color=C.dim,fontSize=T.cap)
            return@GCard
        }
        val w = plan.productiveWindow
        if (w == null) Text("No strong two-hour radiation window in this forecast.",color=C.dim,fontSize=T.cap)
        else {
            val range = w.startsAt.format(planningHourFormat)+" – "+w.endsAt.format(planningHourFormat)
            Text(range,color=C.solar,fontSize=26.sp,fontWeight=FontWeight.Bold)
            Text("Higher predicted radiation · consider flexible loads then",color=C.text,fontSize=T.cap)
            val energy = w.harvestKwh ?: w.referenceKwh
            energy?.let {
                Text("About ${it.f1()} kWh · "+if(w.harvestKwh!=null) "allocated daily harvest estimate" else "reference estimate",
                    color=C.dim,fontSize=T.cap)
            }
        }
        val maximum = remember(plan) { plan.hours.maxOfOrNull { it.radiationWm2 }?.coerceAtLeast(1.0) ?: 1.0 }
        val solarColor = C.solar
        Spacer(Modifier.fillMaxWidth().height(90.dp).padding(top=10.dp).semantics {
            contentDescription = "Tomorrow's hourly forecast radiation, from midnight to midnight. " +
                (w?.let { "Higher-radiation period "+it.startsAt.format(planningHourFormat)+" to "+it.endsAt.format(planningHourFormat)+
                    ". Filled bars mark that window; outlined bars are other forecast hours." }
                    ?: "No strong two-hour window. Outlined bars show forecast radiation.")
        }.drawWithCache {
            val step=size.width/24f
            val bars=plan.hours.mapIndexedNotNull { i,h ->
                val bh=(h.radiationWm2/maximum*size.height).toFloat()
                if(bh>0f) PlanningBar(i*step+step*0.12f,size.height-bh,step*0.76f,bh,solarColor,
                    w!=null && h.startsAt>=w.startsAt && h.endsAt<=w.endsAt)
                else null
            }
            onDrawBehind { bars.forEach { drawPlanningBar(it) } }
        })
        HourlyPlanningAxis()
        if(w!=null) PlanningChartLegend("Higher-radiation window",solarColor,true,"Other forecast hours",solarColor,false)
        else PlanningChartLegend("Forecast radiation",solarColor,false)
        TextButton(onClick={expanded=!expanded}) { Text(if(expanded) "Hide hourly forecast" else "Hourly forecast details") }
        if (expanded) {
            Text("Forecast radiation, not measured panel output",color=C.dim,fontSize=T.cap)
            Text("Hourly energy is allocated from the daily estimate, not a separate harvest prediction. Check live demand, battery reserve and equipment limits. No automatic switching or appliance scheduling.",color=C.dim,fontSize=T.cap)
            plan.hours.forEach { h ->
                val label=h.startsAt.format(planningHourFormat)+" – "+h.endsAt.format(planningHourFormat)
                val energy=h.harvestKwh ?: h.referenceKwh
                RowItem(label, "${h.radiationWm2.f0()} W/m²",
                    (energy?.let { "${it.f1()} kWh estimated · " } ?: "")+
                    (h.temperatureC?.let { "${it.f0()}°C" } ?: "Temp unknown")+
                    (h.cloudPct?.let { " · ${it.f0()}% clouds" } ?: "")+
                    (h.rainMm?.let { " · ${it.f1()} mm rain" } ?: ""))
            }
        }
        Text("Estimated energy, not available spare power. Check live demand and reserve.",color=C.dim,fontSize=T.cap)
    }
}


/** Choose tick density using the rendered font's measured width, not a
 * nominal display width or fixed font-scale heuristic. Exact hourly evidence
 * remains available below the chart. */
@Composable
internal fun HourlyPlanningAxis() {
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val style = TextStyle(fontFamily=Inter,fontSize=11.sp,lineHeight=16.sp,letterSpacing=0.sp,
        fontFeatureSettings="tnum",fontWeight=FontWeight.Medium)
    val labels = listOf("00:00","06:00","12:00","18:00","24:00")
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val widths=labels.associateWith { label ->
            with(density) { measurer.measure(AnnotatedString(label),style=style,softWrap=false,maxLines=1).size.width.toDp() } + 4.dp
        }
        val choices=listOf(labels,listOf("00:00","12:00","24:00"),listOf("00:00","24:00"))
        val ticks=choices.firstOrNull { choice ->
            choice.fold(0.dp) { total,tick -> total+widths.getValue(tick) } + 4.dp*(choice.size-1) <= maxWidth
        }
        if(ticks==null) {
            Text("Local day · 00:00 – 24:00",color=C.dim,style=style)
        } else {
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                ticks.forEach { tick ->
                    Text(tick,modifier=Modifier.width(widths.getValue(tick)).testTag("hourly-axis-tick"),
                        color=C.dim,style=style,softWrap=false,maxLines=1)
                }
            }
        }
    }
}
