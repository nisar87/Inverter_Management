package pk.nisar.solarmaster.core

import java.time.Instant
import java.time.LocalDate
import kotlin.math.abs

enum class ServiceArea { PANELS, INVERTER, OTHER }
data class ServiceMark(val date:LocalDate,val area:ServiceArea)
data class ServiceWindow(val service:LocalDate,val beforeFrom:LocalDate,val beforeThrough:LocalDate,
    val afterFrom:LocalDate,val afterThrough:LocalDate)
enum class OutcomeState { NO_SERVICE, WAITING, OUTSIDE_HISTORY, OVERLAPPING_SERVICE, INSUFFICIENT_EVIDENCE, READY }
data class OutcomePair(val before:LocalDate,val after:LocalDate,val beforeValue:Double,val afterValue:Double,
    val matchedBins:Int=0)
data class ServiceOutcome(val area:ServiceArea,val state:OutcomeState,val window:ServiceWindow?,
    val pairs:List<OutcomePair> = emptyList(),val beforeMedian:Double?=null,val afterMedian:Double?=null,
    val typicalChange:Double?=null)

/** Read-only observational comparisons around an explicitly recorded maintenance date.
 * No causal inference, measured soiling, cooling diagnosis, savings or schedule change.
 * Use fixed non-overlapping date windows; never search for the most favorable result. */
object MaintenanceOutcomeAnalysis {
    const val DAYS=7L
    const val MIN_PAIRS=3
    private fun median(v:List<Double>):Double {
        val a=v.sorted()
        return if(a.size%2==1)a[a.size/2] else (a[a.size/2-1]+a[a.size/2])/2
    }
    fun window(area:ServiceArea,marks:List<ServiceMark>,today:LocalDate,from:LocalDate):ServiceOutcome {
        val mark=marks.filter{it.area==area && it.date<=today}.maxByOrNull{it.date}
            ?:return ServiceOutcome(area,OutcomeState.NO_SERVICE,null)
        val d=mark.date
        val w=ServiceWindow(d,d.minusDays(DAYS),d.minusDays(1),d.plusDays(1),d.plusDays(DAYS))
        val state=when{
            w.beforeFrom<from->OutcomeState.OUTSIDE_HISTORY
            marks.any{it.date in w.beforeFrom..w.afterThrough && it.date<=today && it!=mark}->OutcomeState.OVERLAPPING_SERVICE
            w.afterThrough>=today->OutcomeState.WAITING
            else->OutcomeState.INSUFFICIENT_EVIDENCE
        }
        return ServiceOutcome(area,state,w)
    }

    private data class Weather(val rad:Double,val min:Double,val max:Double)
    private fun weather(rows:List<WeatherDay>):Map<LocalDate,Weather> =
        rows.groupBy{it.date}.mapNotNull{(date,group)->
            val w=group.singleOrNull() ?:return@mapNotNull null
            val r=w.radiationMj?.takeIf{it in 0.0..50.0} ?:return@mapNotNull null
            val lo=w.minC?.takeIf{it in -50.0..60.0} ?:return@mapNotNull null
            val hi=w.maxC?.takeIf{it in lo..60.0} ?:return@mapNotNull null
            date to Weather(r,lo,hi)
        }.toMap()
    private fun weatherDistance(a:Weather,b:Weather):Double? {
        val radLimit=maxOf(1.5,maxOf(a.rad,b.rad)*0.20)
        val rad=abs(a.rad-b.rad);val low=abs(a.min-b.min);val high=abs(a.max-b.max)
        if(rad>radLimit || low>3.0 || high>3.0)return null
        return rad/radLimit+low/3.0+high/3.0
    }
    private data class Candidate(val pair:OutcomePair,val distance:Double)
    // One-to-one matching by conditions only; tie-break by date, never by improvement.
    private fun finish(base:ServiceOutcome,candidates:List<Candidate>):ServiceOutcome {
        val before=mutableSetOf<LocalDate>();val after=mutableSetOf<LocalDate>()
        val pairs=candidates.sortedWith(compareBy<Candidate>{it.distance}.thenBy{it.pair.before}.thenBy{it.pair.after})
            .mapNotNull{val p=it.pair
                if(p.before in before || p.after in after)null else {
                    before.add(p.before);after.add(p.after);p
                }
            }.sortedBy{it.before}
        if(pairs.size<MIN_PAIRS)return base.copy(pairs=pairs)
        val change=if(base.area==ServiceArea.PANELS){
            // Yield is kWh per kWp per kWh/m² of horizontal irradiation, NOT measured PR.
            // A percentage-point difference in this ratio does not establish relative efficiency.
            median(pairs.map{(it.afterValue-it.beforeValue)*100})
        }else median(pairs.map{it.afterValue-it.beforeValue})
        return base.copy(state=OutcomeState.READY,pairs=pairs,beforeMedian=median(pairs.map{it.beforeValue}),
            afterMedian=median(pairs.map{it.afterValue}),typicalChange=change)
    }

    private data class PanelDay(val date:LocalDate,val w:Weather,val yield:Double,val output:Double,
        val charge:Double,val discharge:Double)
    private fun comparable(a:Double,b:Double):Boolean=abs(a-b)<=maxOf(0.5,maxOf(a,b)*0.20)
    /** Require complete measured solar/output/DC intervals on BOTH dates. Daily horizontal
     * radiation, output demand and battery throughput are proxies; shading, curtailed PV,
     * temperature, settings and unrecorded changes may still explain the observed difference. */
    fun panels(base:ServiceOutcome,days:List<PerformanceDay>,weatherRows:List<WeatherDay>,panelKw:Double):ServiceOutcome {
        val w=base.window ?:return base
        if(base.area!=ServiceArea.PANELS || base.state!=OutcomeState.INSUFFICIENT_EVIDENCE ||
            panelKw !in 0.1..100.0)return base
        val climate=weather(weatherRows)
        fun complete(o:EnergyObservation)=o.kwh?.takeIf{o.expectedMinutes==1440 && o.complete && it.isFinite() && it>=0}
        val rows=days.groupBy{it.date}.mapNotNull{(date,group)->
            val day=group.singleOrNull() ?:return@mapNotNull null
            val wx=climate[date]?.takeIf{it.rad>=5.0} ?:return@mapNotNull null
            val pv=complete(day.solar) ?:return@mapNotNull null
            val load=complete(day.output) ?:return@mapNotNull null
            val charge=complete(day.batteryCharge) ?:return@mapNotNull null
            val discharge=complete(day.batteryDischarge) ?:return@mapNotNull null
            val y=pv/(panelKw*wx.rad/3.6)
            if(y !in 0.0..2.0)return@mapNotNull null
            PanelDay(date,wx,y,load,charge,discharge)
        }
        val before=rows.filter{it.date in w.beforeFrom..w.beforeThrough}
        val after=rows.filter{it.date in w.afterFrom..w.afterThrough}
        val candidates=before.flatMap{a->after.mapNotNull{b->
            val distance=weatherDistance(a.w,b.w) ?:return@mapNotNull null
            if(!comparable(a.output,b.output) || !comparable(a.charge,b.charge) ||
                !comparable(a.discharge,b.discharge))return@mapNotNull null
            Candidate(OutcomePair(a.date,b.date,a.yield,b.yield),distance+
                abs(a.output-b.output)/maxOf(0.5,a.output,b.output)+
                abs(a.charge-b.charge)/maxOf(0.5,a.charge,b.charge)+
                abs(a.discharge-b.discharge)/maxOf(0.5,a.discharge,b.discharge))
        }}
        return finish(base,candidates)
    }

    private data class Band(val hour:Int,val load:Int,val pv:Int,val charge:Int,val discharge:Int,val mode:String)
    private data class CoolingPoint(val date:LocalDate,val band:Band,val temp:Double)
    /** Compare median inverter temperature in matching hour/load/solar/current/mode bins.
     * Require at least 20 distinct valid observations per bin and two common bins per pair.
     * Outdoor weather is not a measurement of room or battery temperature. */
    fun cooling(base:ServiceOutcome,samples:List<CoolingMinute>,weatherRows:List<WeatherDay>,
                ratedW:Double,panelW:Double,capacityAh:Double):ServiceOutcome {
        val w=base.window ?:return base
        if(base.area!=ServiceArea.INVERTER || base.state!=OutcomeState.INSUFFICIENT_EVIDENCE ||
            ratedW !in 100.0..100000.0 || panelW !in 100.0..150000.0 ||
            !BatteryIntelligence.validCapacity(capacityAh))return base
        val climate=weather(weatherRows)
        val data=samples.groupBy{it.minute}.values.mapNotNull{group->
            val s=group.singleOrNull() ?:return@mapNotNull null
            if(s.minute !in MeterAccounting.startOf(w.beforeFrom)/60_000 until
                MeterAccounting.startOf(w.afterThrough.plusDays(1))/60_000)return@mapNotNull null
            val time=Instant.ofEpochSecond(s.minute*60L).atZone(MeterAccounting.zone)
            val date=time.toLocalDate()
            if(date==w.service || climate[date]==null)return@mapNotNull null
            val t=s.inverterC?.takeIf{it in 5.0..120.0} ?:return@mapNotNull null
            val l=s.loadW?.takeIf{it in ratedW*0.15..ratedW*1.1} ?:return@mapNotNull null
            val pv=s.pvW?.takeIf{it in 0.0..panelW*1.5} ?:return@mapNotNull null
            val c=s.chargeA?.takeIf{it in 0.0..500.0} ?:return@mapNotNull null
            val d=s.dischargeA?.takeIf{it in 0.0..500.0} ?:return@mapNotNull null
            if(s.mode.isBlank() || s.fault.trim() !in setOf("0","00") || (c>2 && d>2))return@mapNotNull null
            val band=Band(time.hour,(l/ratedW*10).toInt(),(pv/panelW*10).toInt(),
                (c/capacityAh*20).toInt(),(d/capacityAh*20).toInt(),s.mode)
            CoolingPoint(date,band,t)
        }
        val days=data.groupBy{it.date}.mapValues{(_,points)->
            points.groupBy{it.band}.filterValues{it.size>=20}.mapValues{(_,v)->median(v.map{it.temp})}
        }
        val before=days.keys.filter{it in w.beforeFrom..w.beforeThrough}
        val after=days.keys.filter{it in w.afterFrom..w.afterThrough}
        val candidates=before.flatMap{a->after.mapNotNull{b->
            val distance=weatherDistance(climate.getValue(a),climate.getValue(b)) ?:return@mapNotNull null
            val x=days.getValue(a);val y=days.getValue(b)
            val common=x.keys.intersect(y.keys)
            // Require two different hours; two operating bins in one hour are not sufficient.
            if(common.map{it.hour}.distinct().size<2)return@mapNotNull null
            // Median of paired changes, not unrelated medians. Keep a compatible reference
            // median and paired change for this day's displayed before/after values.
            val ref=median(common.map{x.getValue(it)})
            val delta=median(common.map{y.getValue(it)-x.getValue(it)})
            Candidate(OutcomePair(a,b,ref,ref+delta,common.size),distance)
        }}
        return finish(base,candidates)
    }
}
