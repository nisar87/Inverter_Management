package pk.nisar.solarmaster.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import pk.nisar.solarmaster.core.*
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

@Composable
internal fun GridForecastCard(forecast: GridUseForecast?,today: LocalDate,freshWeather: Boolean,audit:GridAuditSummary? = null) {
    var expanded by remember { mutableStateOf(false) }
    val tomorrow=forecast?.predictions?.firstOrNull { it.date==today.plusDays(1) }
    GCard(Modifier.fillMaxWidth().padding(vertical=8.dp)) {
        Text("Tomorrow's grid consumption",color=C.text,fontSize=18.sp,fontWeight=FontWeight.SemiBold)
        if(forecast==null || tomorrow==null) {
            Text("Learning from the breaker’s cumulative energy readings. At least seven qualified recent days are needed.",color=C.dim,fontSize=T.cap)
            return@GCard
        }
        val weather=tomorrow.weather.takeIf { freshWeather }
        val b=weather ?: tomorrow.baseline
        Text("${b.typicalKwh.f1()} kWh",color=C.grid,fontSize=26.sp,fontWeight=FontWeight.Bold)
        Text("${b.lowKwh.f1()}–${b.highKwh.f1()} kWh · planning range",color=C.text,fontSize=T.cap)
        Text(if(weather!=null) "Weather-adjusted historical scenario" else "Recent-use historical scenario",color=C.dim,fontSize=T.cap)
        Text("Includes the pump and other downstream grid loads. Not added to inverter demand or solar shortfall.",color=C.dim,fontSize=T.cap)
        TextButton(onClick={expanded=!expanded}) { Text(if(expanded) "Hide grid outlook" else "Next six days and evidence") }
        if(expanded) {
            val fmt=DateTimeFormatter.ofPattern("EEE, d MMM",Locale.ENGLISH)
            forecast.predictions.forEach { d ->
                val adjusted=d.weather.takeIf { freshWeather }
                val v=adjusted ?: d.baseline
                RowItem(d.date.format(fmt),"${v.typicalKwh.f1()} kWh",
                    "${v.lowKwh.f1()}–${v.highKwh.f1()} kWh · "+if(adjusted!=null) "weather scenario" else "historical scenario")
            }
            RowItem("Qualified counter days",forecast.qualifiedDays.toString(),"Last measured date: ${forecast.lastQualified}")
            RowItem("Weather-matched days",forecast.matchedDays.toString())
            forecast.validation?.let {
                RowItem("Historical comparison","MAE ${it.weatherMaeKwh.f1()} kWh",
                    "Baseline ${it.baselineMaeKwh.f1()} kWh · ${it.days} later exact-boundary days")
            }
            Text("Counter resets, ambiguous duplicates, long observation gaps and uncertain midnight boundaries are excluded or bounded. A weather analog is used only after improving the historical holdout; no extrapolation beyond training weather. This does not establish future accuracy.",color=C.dim,fontSize=T.cap)
            GridAuditEvidence(audit)
            Text("The estimate assumes recent operating and usage patterns. It does not allocate units to either meter, predict a bill or change the 170 kWh allowance. Actual manual meter selection and meter budgets remain in Meters.",color=C.dim,fontSize=T.cap)
        }
    }
}

@Composable
private fun GridAuditEvidence(audit:GridAuditSummary?){
    HorizontalDivider(Modifier.padding(vertical=8.dp))
    Text("Issued forecast accuracy",color=C.text,fontWeight=FontWeight.SemiBold)
    if(audit==null){
        Text("Prospective evidence unavailable. Forecast history begins when qualified predictions are issued on this installation.",color=C.dim,fontSize=T.cap)
        return
    }
    RowItem("Issued / completed targets","${audit.issued} / ${audit.completed}")
    RowItem("Completed but unscored","${audit.unscored}","Missing or uncertain counter evidence beyond allowed bounds")
    fun range(a:Double,b:Double)=if(kotlin.math.abs(a-b)<0.05)"${a.f1()}" else "${a.f1()}–${b.f1()}"
    audit.scores.forEach{v->
        RowItem("${v.lead}-day lead · ${v.count} targets",range(v.selected.maeLow,v.selected.maeHigh)+" kWh MAE",
            "Signed bias "+range(v.selected.biasLow,v.selected.biasHigh)+" kWh")
        Text("Planning range: ${v.selectedRange.inside} inside · ${v.selectedRange.outside} outside · ${v.selectedRange.ambiguous} uncertain",color=C.dim,fontSize=T.cap)
        val baseline=v.pairedBaseline;val weather=v.pairedWeather
        if(baseline!=null && weather!=null)RowItem("Same-target comparison · ${v.pairedCount}",
            range(baseline.maeLow,baseline.maeHigh)+" / "+range(weather.maeLow,weather.maeHigh)+" kWh",
            "Baseline / weather MAE")
    }
    Text("Preserves the first issued prediction for each target and lead. Uses later bounded Tuya counter readings, not reconstructed forecasts; local clock and 28-day retention. Error ranges reflect boundary uncertainty. Small samples do not establish model superiority. No automatic control or tuning.",color=C.dim,fontSize=T.cap)
}
