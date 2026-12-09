package pk.nisar.solarmaster.core

import java.time.Instant
import java.time.LocalDate
import kotlin.math.abs

enum class SunsetFeasibility { SCENARIO_SHORTFALL, WITHIN_SCENARIOS, UNCERTAIN }
data class SunsetAnalog(val date:LocalDate,val chargeAh:Double,val dischargeAh:Double,
    val lowPct:Double,val typicalPct:Double,val highPct:Double)
data class SunsetReadiness(val basedOnMinute:Long,val sunsetMinute:Long,
    val lowPct:Double,val typicalPct:Double,val highPct:Double,
    val minimumRequiredPct:Double,val typicalRequiredPct:Double,val highRequiredPct:Double,
    val feasibility:SunsetFeasibility,val analogs:List<SunsetAnalog>)

/** Conditional sunset charge scenarios from measured historical battery current trajectories.
 * A current, independently anchored reserve is mandatory. Similar weather and starting
 * voltage/current do not establish equal starting SOC, charging mode, load or future conditions.
 * The result is an advisory scenario, not a predicted measured SOC or a control input. */
object SunsetReadinessPlanning {
    const val MIN_ANALOGS=3
    const val HISTORY_DAYS=14L
    private const val START_SAMPLES=5
    private data class Point(val v:Double,val c:Double,val d:Double)
    private fun point(s:BatteryMinute,bankV:Double):Point? {
        val v=s.volts?.takeIf{it in bankV*0.7..bankV*1.5} ?:return null
        val c=s.chargeA?.takeIf{it in 0.0..500.0} ?:return null
        val d=s.dischargeA?.takeIf{it in 0.0..500.0} ?:return null
        if(c>2 && d>2)return null
        return Point(v,c,d)
    }
    private data class Climate(val rad:Double,val min:Double,val max:Double)
    private fun climate(w:WeatherDay):Climate? {
        val rad=w.radiationMj?.takeIf{it in 0.0..50.0} ?:return null
        val lo=w.minC?.takeIf{it in -50.0..60.0} ?:return null
        val hi=w.maxC?.takeIf{it in lo..60.0} ?:return null
        return Climate(rad,lo,hi)
    }
    private fun similar(a:Climate,b:Climate)=
        abs(a.rad-b.rad)<=maxOf(1.5,maxOf(a.rad,b.rad)*0.20) &&
            abs(a.min-b.min)<=3 && abs(a.max-b.max)<=3
    private fun minute(w:WeatherDay,sunset:Boolean):Long? =
        (if(sunset)w.sunset else w.sunrise)?.takeIf{it.toLocalDate()==w.date}
            ?.atZone(MeterAccounting.zone)?.toEpochSecond()?.div(60)
    private fun local(minute:Long)=Instant.ofEpochSecond(minute*60L).atZone(MeterAccounting.zone)
    private fun median(values:List<Double>):Double {
        val a=values.sorted()
        return if(a.size%2==1)a[a.size/2] else (a[a.size/2-1]+a[a.size/2])/2
    }
    private fun comparable(a:Double,b:Double)=abs(a-b)<=maxOf(3.0,maxOf(a,b)*0.25)
    fun validCharge(charge:ReserveEstimate?,nowMinute:Long):Boolean=charge!=null &&
        nowMinute-charge.minute in 0..2 && charge.lowPct in 0.0..100.0 &&
        charge.highPct in charge.lowPct..100.0 && charge.percent in charge.lowPct..charge.highPct &&
        charge.uncertaintyPct in 0.0..30.0 && charge.highPct-charge.lowPct<=30.0

    fun assess(charge:ReserveEstimate?,night:NightDemandForecast,todayWeather:WeatherDay,
               pastWeather:List<WeatherDay>,samples:List<BatteryMinute>,bankV:Double,capacityAh:Double,
               reservePct:Double,nowMinute:Long,trainingFrom:LocalDate):SunsetReadiness? {
        if(!validCharge(charge,nowMinute) || bankV !in 6.0..120.0 ||
            !BatteryIntelligence.validCapacity(capacityAh) || reservePct !in 0.0..90.0)return null
        val r=charge!!
        val today=local(nowMinute).toLocalDate()
        if(todayWeather.date!=today || local(r.minute).toLocalDate()!=today || trainingFrom>today)return null
        val target=night.fromMinute
        val duration=target-r.minute
        val sun=minute(todayWeather,true) ?:return null
        val rise=minute(todayWeather,false) ?:return null
        if(duration !in 30L..600L || target<=nowMinute || local(target).toLocalDate()!=today ||
            abs(sun-target)>30 || rise>=sun || r.minute-START_SAMPLES+1<rise ||
            night.toMinute-target !in 180L..1200L || night.nights<NightDemand.MIN_NIGHTS)return null
        val demand=NightBatteryPlanning.assess(night,bankV*capacityAh,reservePct,r,nowMinute) ?:return null
        val climate=climate(todayWeather) ?:return null
        val data=samples.asSequence().filter{it.minute in nowMinute-(HISTORY_DAYS+1)*1440..nowMinute}
            .groupBy{it.minute}.mapValues{(_,rows)->rows.singleOrNull()?.let{point(it,bankV)}}
        fun startAt(m:Long):Point? {
            val rows=(m-START_SAMPLES+1..m).mapNotNull{data[it]}
            if(rows.size!=START_SAMPLES)return null
            return Point(rows.map{it.v}.average(),rows.map{it.c}.average(),rows.map{it.d}.average())
        }
        val initial=startAt(r.minute) ?:return null
        val time=local(r.minute).toLocalTime()
        val analogs=pastWeather.groupBy{it.date}.values.mapNotNull{group->
            val w=group.singleOrNull() ?:return@mapNotNull null
            if(w.date !in maxOf(trainingFrom,today.minusDays(HISTORY_DAYS))..today.minusDays(1) ||
                !similar(climate,climate(w) ?:return@mapNotNull null))return@mapNotNull null
            val start=w.date.atTime(time).atZone(MeterAccounting.zone).toEpochSecond()/60
            val end=minute(w,true) ?:return@mapNotNull null
            val pastRise=minute(w,false) ?:return@mapNotNull null
            if(end-start !in 30L..630L || abs((end-start)-duration)>30 || start-START_SAMPLES+1<pastRise)return@mapNotNull null
            val first=startAt(start) ?:return@mapNotNull null
            if(abs(first.v-initial.v)>bankV*0.03 || !comparable(first.c,initial.c) ||
                !comparable(first.d,initial.d))return@mapNotNull null
            val rows=(start..end).mapNotNull{data[it]}
            if(rows.size.toLong()!=end-start+1)return@mapNotNull null
            var low=r.lowPct;var mid=r.percent;var high=r.highPct
            var chargeAh=0.0;var dischargeAh=0.0
            // Same capacity/current sensitivity assumptions as the existing anchored estimator.
            // Apply each interval in order so clipping at full or empty is not netted away.
            for((a,b) in rows.zipWithNext()){
                val c=(a.c+b.c)/120.0;val d=(a.d+b.d)/120.0
                chargeAh+=c;dischargeAh+=d
                low=(low+100*(0.70*c/(capacityAh*1.05)-d/(capacityAh*0.65))).coerceIn(0.0,100.0)
                mid=(mid+100*(0.85*c-d)/capacityAh).coerceIn(0.0,100.0)
                high=(high+100*(0.95*c/(capacityAh*0.65)-d/(capacityAh*1.05))).coerceIn(0.0,100.0)
            }
            val drift=minOf(30.0,(chargeAh+dischargeAh)/capacityAh*5+(end-start)/1440.0*2)
            SunsetAnalog(w.date,chargeAh,dischargeAh,(minOf(low,mid)-drift).coerceAtLeast(0.0),mid,
                (maxOf(high,mid)+drift).coerceAtMost(100.0))
        }.sortedBy{it.date}
        if(analogs.size<MIN_ANALOGS)return null
        val low=analogs.minOf{it.lowPct};val high=analogs.maxOf{it.highPct}
        val mid=median(analogs.map{it.typicalPct})
        val minimum=reservePct+100*night.lowKwh/(bankV*capacityAh/1000*NightBatteryPlanning.HIGH_CAPACITY_FACTOR*
            NightBatteryPlanning.HIGH_EFFICIENCY)
        val outcome=when{
            high<minimum->SunsetFeasibility.SCENARIO_SHORTFALL
            low>=demand.highRequiredPct->SunsetFeasibility.WITHIN_SCENARIOS
            else->SunsetFeasibility.UNCERTAIN
        }
        return SunsetReadiness(r.minute,target,low,mid,high,minimum,demand.typicalRequiredPct,demand.highRequiredPct,outcome,analogs)
    }
}
