package pk.nisar.solarmaster.core

import java.time.LocalDate
import kotlin.math.abs

/** Period totals are observed intervals only, never extrapolated to missing time. */
data class ReviewEnergy(val observedKwh:Double?,val coveredMinutes:Int,val expectedMinutes:Int,
    val completeDays:Int,val expectedDays:Int){
    val coveragePct:Double get()=coveredMinutes*100.0/expectedMinutes
}
data class ReviewPeriod(val from:LocalDate,val through:LocalDate,val solar:ReviewEnergy,
    val output:ReviewEnergy,val charge:ReviewEnergy,val discharge:ReviewEnergy)
enum class ReviewPattern { DEMAND_ABOVE_REFERENCE, HARVEST_BELOW_REFERENCE }
data class ReviewComparison(val date:LocalDate,val observed:Double,val reference:Double,val referenceDays:Int)
data class ReviewFinding(val pattern:ReviewPattern,val checkedDays:Int,val examples:List<ReviewComparison>){
    val repeated:Boolean get()=examples.size>=2
}
data class InstallationReview(val week:ReviewPeriod,val previousWeek:ReviewPeriod,val month:ReviewPeriod,
    val demand:ReviewFinding,val solar:ReviewFinding,val latestWeather:LocalDate?)

/** Deterministic, local evidence review of completed dates. Repeated deviations are inspection
 * cues, not fault diagnoses. Never compare partial day totals as though they were whole days.
 * Solar yield uses horizontal irradiation and similar recorded load/DC throughput as proxies;
 * unknown curtailment, shading, equipment changes and weather errors remain possible.
 * No health score, tariff, physical action, notification or control input. */
object InstallationReviewAnalysis {
    const val HISTORY_DAYS=30L
    private const val MIN_DEMAND_REFERENCES=3
    private const val MIN_SOLAR_REFERENCES=5
    private fun median(values:List<Double>):Double{
        val v=values.sorted()
        return if(v.size%2==1)v[v.size/2] else (v[v.size/2-1]+v[v.size/2])/2
    }
    private fun valid(o:EnergyObservation?,limit:Double):EnergyObservation? {
        if(o==null || o.expectedMinutes!=1440 || o.coveredMinutes !in 0..1440 ||
            o.largestMissingRun !in 0..(1440-o.coveredMinutes))return null
        if(o.coveredMinutes==0)return null
        val k=o.kwh ?:return null
        if(k !in 0.0..(o.coveredMinutes*limit/60_000.0+1e-8))return null
        return o
    }
    private fun full(o:EnergyObservation?,limit:Double)=valid(o,limit)?.takeIf{it.complete}?.kwh
    private fun period(from:LocalDate,through:LocalDate,days:Map<LocalDate,PerformanceDay>,
        pvLimit:Double,loadLimit:Double,dcLimit:Double):ReviewPeriod{
        val dates=generateSequence(from){it.plusDays(1)}.takeWhile{it<=through}.toList()
        fun channel(limit:Double,pick:(PerformanceDay)->EnergyObservation):ReviewEnergy{
            val values=dates.mapNotNull{d->valid(days[d]?.let(pick),limit)}
            return ReviewEnergy(if(values.isEmpty())null else values.sumOf{it.kwh!!},
                values.sumOf{it.coveredMinutes},dates.size*1440,values.count{it.complete},dates.size)
        }
        return ReviewPeriod(from,through,channel(pvLimit){it.solar},channel(loadLimit){it.output},
            channel(dcLimit){it.batteryCharge},channel(dcLimit){it.batteryDischarge})
    }
    /** Compare each complete recent weekday against three earlier occurrences of that weekday.
     * The recent seven dates never train their own baseline. Require a meaningful absolute and
     * relative increase on two distinct days before a repeated-demand cue is shown. */
    private fun demand(days:Map<LocalDate,PerformanceDay>,today:LocalDate,limit:Double):ReviewFinding{
        val from=today.minusDays(7)
        val baseline=days.values.filter{it.date<from}.mapNotNull{d->
            full(d.output,limit)?.let{d.date to it}
        }
        var checked=0
        val examples=days.values.filter{it.date in from..today.minusDays(1)}.sortedBy{it.date}.mapNotNull{d->
            val value=full(d.output,limit) ?:return@mapNotNull null
            val refs=baseline.filter{it.first.dayOfWeek==d.date.dayOfWeek}.map{it.second}
            if(refs.size<MIN_DEMAND_REFERENCES)return@mapNotNull null
            val ref=median(refs)
            checked++
            if(value-ref>=1.0 && value>=ref*1.30)
                ReviewComparison(d.date,value,ref,refs.size) else null
        }
        return ReviewFinding(ReviewPattern.DEMAND_ABOVE_REFERENCE,checked,examples)
    }
    private data class SolarDay(val date:LocalDate,val radiation:Double,val minC:Double,val maxC:Double,
        val normalized:Double,val output:Double,val charge:Double,val discharge:Double)
    private fun comparable(a:Double,b:Double)=abs(a-b)<=maxOf(0.5,maxOf(a,b)*0.2)
    private fun solar(days:Map<LocalDate,PerformanceDay>,today:LocalDate,weather:List<WeatherDay>,
        panelKw:Double,pvLimit:Double,loadLimit:Double,dcLimit:Double):Pair<ReviewFinding,LocalDate?>{
        val climate=weather.filter{it.date in today.minusDays(HISTORY_DAYS)..today.minusDays(1)}
            .groupBy{it.date}.mapNotNull{(date,group)->
                val w=group.singleOrNull() ?:return@mapNotNull null
                val r=w.radiationMj?.takeIf{it in 5.0..50.0} ?:return@mapNotNull null
                val lo=w.minC?.takeIf{it in -50.0..60.0} ?:return@mapNotNull null
                val hi=w.maxC?.takeIf{it in lo..60.0} ?:return@mapNotNull null
                date to Triple(r,lo,hi)
            }.toMap()
        val end=climate.keys.maxOrNull()
        if(end==null || end<today.minusDays(9))return ReviewFinding(
            ReviewPattern.HARVEST_BELOW_REFERENCE,0,emptyList()) to end
        val start=end.minusDays(6)
        val measured=days.values.mapNotNull{d->
            val w=climate[d.date] ?:return@mapNotNull null
            val pv=full(d.solar,pvLimit) ?:return@mapNotNull null
            val load=full(d.output,loadLimit) ?:return@mapNotNull null
            val c=full(d.batteryCharge,dcLimit) ?:return@mapNotNull null
            val dis=full(d.batteryDischarge,dcLimit) ?:return@mapNotNull null
            val normalized=pv/(panelKw*w.first/3.6)
            if(normalized !in 0.0..2.0)return@mapNotNull null
            SolarDay(d.date,w.first,w.second,w.third,normalized,load,c,dis)
        }
        val baseline=measured.filter{it.date<start}
        var checked=0
        val examples=measured.filter{it.date in start..end}.sortedBy{it.date}.mapNotNull{d->
            val refs=baseline.filter{b->
                abs(d.radiation-b.radiation)<=maxOf(1.5,maxOf(d.radiation,b.radiation)*0.20) &&
                    abs(d.minC-b.minC)<=3.0 && abs(d.maxC-b.maxC)<=3.0 &&
                    comparable(d.output,b.output) && comparable(d.charge,b.charge) &&
                    comparable(d.discharge,b.discharge)
            }
            if(refs.size<MIN_SOLAR_REFERENCES)return@mapNotNull null
            val ref=median(refs.map{it.normalized})
            checked++
            if(ref-d.normalized>=0.10 && d.normalized<=ref*0.75)
                ReviewComparison(d.date,d.normalized,ref,refs.size) else null
        }
        return ReviewFinding(ReviewPattern.HARVEST_BELOW_REFERENCE,checked,examples) to end
    }
    /** Exact calendar report periods (7 or 28–31 dates). Same channel validation and
     * accounting as the rolling review; a shorter eligible epoch leaves explicit gaps. */
    fun summarize(raw:List<PerformanceDay>,from:LocalDate,through:LocalDate,today:LocalDate,
                  panelKw:Double,ratedW:Double,bankV:Double,eligibleFrom:LocalDate):ReviewPeriod?{
        val n=java.time.temporal.ChronoUnit.DAYS.between(from,through)+1
        if(n !in 1L..31L || through>=today || panelKw !in 0.1..100.0 ||
            ratedW !in 100.0..100000.0 || bankV !in 6.0..120.0)return null
        val days=raw.filter{it.date in maxOf(from,eligibleFrom)..through}
            .groupBy{it.date}.mapNotNull{(date,rows)->rows.singleOrNull()?.let{date to it}}.toMap()
        return period(from,through,days,panelKw*1500,ratedW*1.5,bankV*1.5*500)
    }

    fun review(raw:List<PerformanceDay>,weather:List<WeatherDay>,today:LocalDate,
               panelKw:Double,ratedW:Double,bankV:Double,eligibleFrom:LocalDate):InstallationReview?{
        if(panelKw !in 0.1..100.0 || ratedW !in 100.0..100000.0 || bankV !in 6.0..120.0)return null
        val from=maxOf(today.minusDays(HISTORY_DAYS),eligibleFrom)
        // Ambiguous duplicate dates cannot silently become usable data.
        val days=raw.filter{it.date in from..today.minusDays(1)}
            .groupBy{it.date}.mapNotNull{(date,rows)->rows.singleOrNull()?.let{date to it}}.toMap()
        val pv=panelKw*1500;val load=ratedW*1.5;val dc=bankV*1.5*500
        val solar=solar(days,today,weather,panelKw,pv,load,dc)
        return InstallationReview(
            period(today.minusDays(7),today.minusDays(1),days,pv,load,dc),
            period(today.minusDays(14),today.minusDays(8),days,pv,load,dc),
            period(today.minusDays(HISTORY_DAYS),today.minusDays(1),days,pv,load,dc),
            demand(days,today,load),solar.first,solar.second)
    }
}
