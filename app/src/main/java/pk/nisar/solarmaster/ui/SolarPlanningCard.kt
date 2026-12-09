package pk.nisar.solarmaster.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import pk.nisar.solarmaster.core.*
import java.time.format.DateTimeFormatter

private val planningHourFormat = DateTimeFormatter.ofPattern("HH:mm")

/** A compact planning hint, then a chart and optional exact hourly breakdown. */
@Composable
internal fun SolarPlanningCard(plan: SolarDayPlan?, fresh: Boolean) {
    var expanded by remember { mutableStateOf(false) }
    GCard(Modifier.fillMaxWidth().padding(vertical=8.dp)) {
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
        val maximum = plan.hours.maxOfOrNull { it.radiationWm2 }?.coerceAtLeast(1.0) ?: 1.0
        Canvas(Modifier.fillMaxWidth().height(90.dp).padding(top=10.dp).semantics {
            contentDescription = "Tomorrow's hourly forecast radiation, from midnight to midnight. " +
                (w?.let { "Higher-radiation period "+it.startsAt.format(planningHourFormat)+" to "+it.endsAt.format(planningHourFormat) } ?: "No strong two-hour window")
        }) {
            val step=size.width/24f
            plan.hours.forEachIndexed { i,h ->
                val bh=(h.radiationWm2/maximum*size.height).toFloat()
                if(bh>0f) {
                    val highlighted=w!=null && h.startsAt>=w.startsAt && h.endsAt<=w.endsAt
                    drawRoundRect(C.solar.copy(alpha=if(highlighted) 1f else 0.44f),
                        Offset(i*step+step*0.12f,size.height-bh),Size(step*0.76f,bh),
                        CornerRadius(2.dp.toPx(),2.dp.toPx()))
                }
            }
        }
        HourlyPlanningAxis()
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


/** Reduce tick density on compact screens and at increased font scale. The hourly list
 * remains available as an accessible text alternative to the visual chart. */
@Composable
internal fun HourlyPlanningAxis() {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val scale = androidx.compose.ui.platform.LocalDensity.current.fontScale.coerceAtLeast(1f)
        val ticks = if (maxWidth.value / scale >= 260f)
            listOf("00:00","06:00","12:00","18:00","24:00")
        else listOf("00:00","12:00","24:00")
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
            ticks.forEach { Text(it,color=C.dim,fontSize=11.sp,maxLines=1) }
        }
    }
}
