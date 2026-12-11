package pk.nisar.solarmaster.core

import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.math.abs

/** First published local forecast for a target and lead. When weather is selected,
 * its contemporaneous baseline is retained for a fair paired comparison. */
data class IssuedGridForecast(val date:LocalDate,val issuedAt:Long,val lead:Int,
    val baseline:GridUseBand,val weather:GridUseBand?,val weatherAt:Long?)
data class GridErrorBand(val maeLow:Double,val maeHigh:Double,val biasLow:Double,val biasHigh:Double)
data class GridRangeHits(val inside:Int,val outside:Int,val ambiguous:Int)
data class GridAuditScore(val lead:Int,val count:Int,val selected:GridErrorBand,
    val selectedRange:GridRangeHits,val pairedCount:Int,val pairedBaseline:GridErrorBand?,
    val pairedWeather:GridErrorBand?)
data class GridAuditSummary(val issued:Int,val completed:Int,val unscored:Int,val scores:List<GridAuditScore>)

/** Prospective local audit, not retrospective weather-model selection.
 * Counter boundaries provide actual intervals, not exact consumption if uncertain.
 * Preserve the first issuance; never choose a better later forecast after the fact.
 * A local wall clock is not trusted server time. No physical control or model tuning. */
object GridForecastAudit {
    const val RETENTION_DAYS=28L
    const val MAX_RECORDS=210
    private fun band(b:GridUseBand)=b.highKwh in 0.0..10000.0 &&
        b.lowKwh in 0.0..b.highKwh && b.typicalKwh in b.lowKwh..b.highKwh
    private fun key(r:IssuedGridForecast)=r.date to r.lead
    fun valid(r:IssuedGridForecast):Boolean =
        r.issuedAt>0 && r.lead in 1..6 &&
            ChronoUnit.DAYS.between(MeterAccounting.date(r.issuedAt),r.date)==r.lead.toLong() &&
            band(r.baseline) && if(r.weather==null)r.weatherAt==null else
                band(r.weather) && r.weatherAt!=null && WeatherPolicy.fresh(r.weatherAt,r.issuedAt)

    fun record(existing:List<IssuedGridForecast>,forecast:GridUseForecast?,
               issuedAt:Long,weatherAt:Long?):List<IssuedGridForecast> {
        if(issuedAt<=0 || existing.any{!valid(it) || it.issuedAt>issuedAt} ||
            existing.map(::key).distinct().size!=existing.size)return existing
        val today=MeterAccounting.date(issuedAt)
        val previous=existing.filter{it.date in today.minusDays(RETENTION_DAYS)..today.plusDays(6)}
        val added=if(forecast==null || forecast.qualifiedDays<GridUsePlanning.MIN_DAYS ||
            forecast.lastQualified !in today.minusDays(3)..today.minusDays(1)) emptyList() else
            forecast.predictions.groupBy{it.date}.values.mapNotNull{group->
                val p=group.singleOrNull() ?:return@mapNotNull null
                if(p.date !in today.plusDays(1)..today.plusDays(6))return@mapNotNull null
                val weather=p.weather.takeIf{weatherAt!=null && WeatherPolicy.fresh(weatherAt,issuedAt)}
                IssuedGridForecast(p.date,issuedAt,ChronoUnit.DAYS.between(today,p.date).toInt(),
                    p.baseline,weather,weatherAt.takeIf{weather!=null}).takeIf(::valid)
            }
        return (previous+added).distinctBy(::key)
            .sortedWith(compareBy<IssuedGridForecast>{it.issuedAt}.thenBy{it.date}).takeLast(MAX_RECORDS)
    }

    private data class Match(val row:IssuedGridForecast,val low:Double,val high:Double)
    private data class Error(val low:Double,val high:Double){
        val maeLow get()=if(low<=0 && high>=0)0.0 else minOf(abs(low),abs(high))
        val maeHigh get()=maxOf(abs(low),abs(high))
    }
    private fun errors(rows:List<Match>,pick:(IssuedGridForecast)->GridUseBand):GridErrorBand {
        val e=rows.map{m->Error(pick(m.row).typicalKwh-m.high,pick(m.row).typicalKwh-m.low)}
        return GridErrorBand(e.map{it.maeLow}.average(),e.map{it.maeHigh}.average(),
            e.map{it.low}.average(),e.map{it.high}.average())
    }
    private fun selected(r:IssuedGridForecast)=r.weather ?:r.baseline
    fun score(records:List<IssuedGridForecast>,actual:List<GridUseDay>,today:LocalDate):GridAuditSummary {
        val rows=records.filter{valid(it) && it.date in today.minusDays(RETENTION_DAYS)..today.plusDays(6)}
            .groupBy(::key).values.mapNotNull{it.singleOrNull()}
        val completed=rows.filter{it.date<today}
        val byDate=actual.groupBy{it.date}
        val matches=completed.mapNotNull{r->
            val d=byDate[r.date]?.singleOrNull() ?:return@mapNotNull null
            if(d.upper !in 0.0..100000.0 || d.lower !in 0.0..d.upper ||
                d.typical !in d.lower..d.upper || d.upper-d.lower>100.0)return@mapNotNull null
            Match(r,d.lower/100,d.upper/100)
        }
        val scores=matches.groupBy{it.row.lead}.map{(lead,m)->
            val paired=m.filter{it.row.weather!=null}
            val inside=m.count{it.low>=selected(it.row).lowKwh && it.high<=selected(it.row).highKwh}
            val outside=m.count{it.high<selected(it.row).lowKwh || it.low>selected(it.row).highKwh}
            GridAuditScore(lead,m.size,errors(m,::selected),GridRangeHits(inside,outside,m.size-inside-outside),
                paired.size,if(paired.isEmpty())null else errors(paired){it.baseline},
                if(paired.isEmpty())null else errors(paired){it.weather!!})
        }.sortedBy{it.lead}
        return GridAuditSummary(rows.size,completed.size,completed.size-matches.size,scores)
    }
}
