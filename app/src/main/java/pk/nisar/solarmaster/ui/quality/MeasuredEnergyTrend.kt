package pk.nisar.solarmaster.ui.quality

import androidx.compose.foundation.layout.*
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import pk.nisar.solarmaster.core.EnergyObservation
import pk.nisar.solarmaster.core.PerformanceSummary
import pk.nisar.solarmaster.ui.C
import pk.nisar.solarmaster.ui.T
import pk.nisar.solarmaster.ui.f1
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Presentation only. One slot for every completed date; missing/duplicate
 * rows are not converted to zero. Both plots use the same observed kWh scale.
 * No extrapolation, grid import, or calculated performance claim. */
private data class TrendPoint(val date:LocalDate,val value:Double?,val complete:Boolean)
private data class TrendSeries(val solar:List<TrendPoint>,val output:List<TrendPoint>,val maximum:Double)
private val dayLabel=DateTimeFormatter.ofPattern("d MMM",Locale.ENGLISH)

private fun buildTrend(s:PerformanceSummary):TrendSeries? {
    if(s.through<s.from)return null
    val start=maxOf(s.from,s.through.minusDays(6))
    val dates=generateSequence(start){it.plusDays(1)}.take(7).takeWhile{it<=s.through}.toList()
    val rows=s.days.groupBy{it.date}
    fun point(d:LocalDate,o:EnergyObservation?):TrendPoint {
        if(o==null || o.expectedMinutes<=0 || o.coveredMinutes !in 1..o.expectedMinutes)
            return TrendPoint(d,null,false)
        val kwh=o.kwh?.takeIf{it.isFinite() && it>=0.0}
        return TrendPoint(d,kwh,kwh!=null && o.complete)
    }
    val solar=dates.map{d->point(d,rows[d]?.singleOrNull()?.solar)}
    val output=dates.map{d->point(d,rows[d]?.singleOrNull()?.output)}
    return TrendSeries(solar,output,(solar+output).mapNotNull{it.value}.maxOrNull() ?: 0.0)
}

@Composable
internal fun MeasuredEnergyTrend(summary:PerformanceSummary) {
    val trend=remember(summary){buildTrend(summary)} ?: return
    if(trend.solar.isEmpty())return
    HorizontalDivider(Modifier.padding(vertical=8.dp))
    Text("Recent measured energy",color=C.text,fontWeight=FontWeight.SemiBold,fontSize=T.body)
    Text(trend.solar.first().date.format(dayLabel)+" – "+trend.solar.last().date.format(dayLabel)+
        " · completed local dates",color=C.dim,fontSize=T.cap)
    Text(if(trend.maximum>0.0) "Shared observed scale: 0–"+trend.maximum.f1()+" kWh"
        else "No positive measured energy in these dates.",color=C.dim,fontSize=T.cap)
    TrendPlot("Solar harvested",trend.solar,trend.maximum,C.solar)
    TrendPlot("Inverter demand",trend.output,trend.maximum,C.load)
    Text("Filled: complete · outline: partial total. Dash: complete zero · ring: partial zero · cross: unavailable.",
        color=C.dim,fontSize=T.cap)
    Text("Partial bars show only observed energy; missing intervals are not estimated. Separate flows, not a combined total or grid import.",
        color=C.dim,fontSize=T.cap)
}

@Composable
private fun TrendPlot(label:String,points:List<TrendPoint>,maximum:Double,color:Color) {
    val muted=C.dim
    val description=remember(label,points){
        label+" daily measured energy. "+points.joinToString("; "){p->
            p.date.format(dayLabel)+": "+(p.value?.let{it.f1()+" kWh "+if(p.complete)"complete" else "partial total"} ?: "unavailable")
        }
    }
    Text(label,color=C.text,fontSize=T.cap,fontWeight=FontWeight.Medium,
        modifier=Modifier.padding(top=8.dp))
    Spacer(Modifier.fillMaxWidth().height(64.dp).padding(vertical=4.dp).semantics {
        contentDescription=description
    }.drawWithCache {
        val plotWidth=size.width
        val plotHeight=size.height
        val step=plotWidth/points.size
        val marker=minOf(3.dp.toPx(),step*0.18f,plotHeight*0.15f)
        val baseline=(plotHeight-marker*2).coerceAtLeast(0f)
        val bars=points.mapIndexedNotNull{i,p->
            val v=p.value
            if(v==null || v<=0.0 || maximum<=0.0)null
            else {
                val height=(v/maximum*baseline).toFloat()
                PlanningBar(i*step+step*0.18f,baseline-height,step*0.64f,height,color,p.complete)
            }
        }
        onDrawBehind {
            bars.forEach{drawPlanningBar(it)}
            points.forEachIndexed{i,p->
                val x=(i+0.5f)*step
                val y=baseline+marker
                val line=1.3.dp.toPx().coerceAtMost(marker)
                if(p.value==null) {
                    drawLine(muted,Offset(x-marker,y-marker),Offset(x+marker,y+marker),line)
                    drawLine(muted,Offset(x-marker,y+marker),Offset(x+marker,y-marker),line)
                } else if(p.value==0.0) {
                    if(p.complete)drawLine(color,Offset(x-marker,y),Offset(x+marker,y),line)
                    else drawCircle(color,marker,Offset(x,y),style=Stroke(line))
                }
            }
        }
    })
}
