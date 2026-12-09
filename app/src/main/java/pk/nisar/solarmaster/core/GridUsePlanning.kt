package pk.nisar.solarmaster.core

import java.time.LocalDate
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.sqrt

/** Measured whole-house cumulative grid counter, including grid-only loads such as the pump.
 * All three energy values are hundredths of a kWh. Boundary interpolation is never exact evidence. */
data class GridUseDay(val date: LocalDate, val lower: Double, val typical: Double, val upper: Double)
data class GridUseBand(val lowKwh: Double,val typicalKwh: Double,val highKwh: Double)
data class GridWeatherValidation(val days: Int,val baselineMaeKwh: Double,val weatherMaeKwh: Double)
data class GridUsePrediction(val date: LocalDate,val baseline: GridUseBand,val weather: GridUseBand?)
data class GridUseForecast(val qualifiedDays: Int,val lastQualified: LocalDate,
    val predictions: List<GridUsePrediction>,val validation: GridWeatherValidation?,
    val matchedDays: Int)

/**
 * Independent planning only. Never infer grid import from PV/load differences,
 * add a pump estimate to the counter, predict billing rates, or authorize switching.
 * The cumulative counter continues across physical meter selections. The repository
 * restricts observations to the recorded breaker identity epoch.
 */
object GridUsePlanning {
    const val LOOKBACK_DAYS = 28
    const val MIN_DAYS = 7
    const val MIN_WEATHER_TRAIN = 12
    const val HOLDOUT = 5
    const val BOUNDARY_MS = 30*60_000L
    const val MAX_INTERIOR_GAP_MS = 2*3600_000L
    private const val MAX_BOUNDARY_WIDTH = 100.0 // at most 1 kWh of combined boundary uncertainty
    private const val MAX_DAILY = 100_000.0 // broad corruption bound, NOT an electrical rating

    private data class Boundary(val low: Double,val estimate: Double,val high: Double)
    private fun boundary(a: CounterObservation,b: CounterObservation,t: Long): Boundary? {
        if(a.atMs==t) return Boundary(a.raw.toDouble(),a.raw.toDouble(),a.raw.toDouble())
        if(b.atMs==t) return Boundary(b.raw.toDouble(),b.raw.toDouble(),b.raw.toDouble())
        if(a.atMs>=t || b.atMs<=t || t-a.atMs>BOUNDARY_MS || b.atMs-t>BOUNDARY_MS || b.raw<a.raw) return null
        val lo=a.raw.toDouble(); val hi=b.raw.toDouble()
        return Boundary(lo,lo+(hi-lo)*(t-a.atMs).toDouble()/(b.atMs-a.atMs),hi)
    }

    /** Reject resets, duplicate timestamps, invalid readings, long observation gaps and
     * unbounded midnight values. Small boundary steps produce explicit monotone bounds.
     * The sum is for the breaker, not assigned to either physical meter. */
    fun measuredDays(observations: List<CounterObservation>,today: LocalDate,nowMs: Long,
                     from: LocalDate=today.minusDays(LOOKBACK_DAYS.toLong())): List<GridUseDay> {
        if(MeterAccounting.date(nowMs)!=today) return emptyList()
        val firstDay=maxOf(from,today.minusDays(LOOKBACK_DAYS.toLong()))
        if(!firstDay.isBefore(today)) return emptyList()
        val startLimit=MeterAccounting.startOf(firstDay)-BOUNDARY_MS
        val endLimit=minOf(nowMs,MeterAccounting.startOf(today)+BOUNDARY_MS)
        val obs=observations.filter { it.atMs in startLimit..endLimit }.sortedBy { it.atMs }
        return (1..LOOKBACK_DAYS).mapNotNull { back ->
            val date=today.minusDays(back.toLong())
            if(date<firstDay) return@mapNotNull null
            val start=MeterAccounting.startOf(date);val end=MeterAccounting.startOf(date.plusDays(1))
            val lo=obs.indexOfLast { it.atMs<=start };val hi=obs.indexOfFirst { it.atMs>=end }
            if(lo<0 || hi<=lo) return@mapNotNull null
            if(obs.getOrNull(lo-1)?.atMs==obs[lo].atMs || obs.getOrNull(hi+1)?.atMs==obs[hi].atMs) return@mapNotNull null
            val rows=obs.subList(lo,hi+1)
            if(rows.any { it.raw !in 0L..1_000_000_000_000L } ||
                rows.zipWithNext().any { (a,b) -> b.atMs-a.atMs !in 1..MAX_INTERIOR_GAP_MS || b.raw<a.raw }) return@mapNotNull null
            val a=boundary(rows[0],rows[1],start) ?: return@mapNotNull null
            val b=boundary(rows[rows.lastIndex-1],rows.last(),end) ?: return@mapNotNull null
            val lower=(b.low-a.high).coerceAtLeast(0.0)
            val upper=b.high-a.low
            val typical=b.estimate-a.estimate
            if(upper !in lower..MAX_DAILY || typical !in lower..upper || upper-lower>MAX_BOUNDARY_WIDTH) return@mapNotNull null
            GridUseDay(date,lower,typical,upper)
        }.sortedBy { it.date }
    }

    private fun percentile(v: List<Double>,p: Double): Double =
        v.sorted()[(ceil(v.size*p).toInt()-1).coerceIn(0,v.lastIndex)]
    private fun band(days: List<GridUseDay>): GridUseBand {
        val mid=percentile(days.map { it.typical },0.5)/100
        return GridUseBand(minOf(mid,percentile(days.map { it.lower },0.2)/100),
            mid,maxOf(mid,percentile(days.map { it.upper },0.8)/100))
    }
    private data class Features(val temp: Double,val radiation: Double)
    private data class Matched(val day: GridUseDay,val f: Features)
    private fun features(w: WeatherDay): Features? {
        val min=w.minC?.takeIf { it.isFinite() && it in -50.0..65.0 } ?: return null
        val max=w.maxC?.takeIf { it.isFinite() && it in min..65.0 } ?: return null
        val rad=w.radiationMj?.takeIf { it.isFinite() && it in 0.0..50.0 } ?: return null
        return Features((min+max)/2,rad)
    }
    /** Three nearest historical weather analogs. Do not extrapolate outside either
     * observed feature range or rely on a single distant analog. */
    private fun analog(train: List<Matched>,target: Features): GridUseBand? {
        if(train.size<MIN_WEATHER_TRAIN) return null
        val minT=train.minOf { it.f.temp };val maxT=train.maxOf { it.f.temp }
        val minR=train.minOf { it.f.radiation };val maxR=train.maxOf { it.f.radiation }
        if(target.temp !in minT..maxT || target.radiation !in minR..maxR ||
            (maxT-minT<3.0 && maxR-minR<3.0)) return null
        val dt=maxOf(3.0,maxT-minT);val dr=maxOf(3.0,maxR-minR)
        val nearest=train.map { m ->
            val x=(m.f.temp-target.temp)/dt;val y=(m.f.radiation-target.radiation)/dr
            m to sqrt(x*x+y*y)
        }.sortedWith(compareBy<Pair<Matched,Double>> { it.second }.thenByDescending { it.first.day.date }).take(3)
        if(nearest.last().second>0.75) return null
        return band(nearest.map { it.first.day })
    }

    /** Weather selection is evaluated chronologically on five fully bounded later days.
     * Both candidates score the same held-out days; require meaningful improvement.
     * Historical weather is retrospective, not proof of future forecast accuracy.
     * Stale measurement history cannot generate a new forecast. */
    fun forecast(today: LocalDate,days: List<GridUseDay>,history: List<WeatherDay>,
                 future: List<WeatherDay>): GridUseForecast? {
        val qualified=days.filter { it.date in today.minusDays(LOOKBACK_DAYS.toLong())..today.minusDays(1) }
            .groupBy { it.date }.values.mapNotNull { group -> group.singleOrNull()?.takeIf {
                it.upper.isFinite() && it.upper in 0.0..MAX_DAILY && it.lower in 0.0..it.upper &&
                    it.typical in it.lower..it.upper && it.upper-it.lower<=MAX_BOUNDARY_WIDTH
            } }.sortedBy { it.date }
        if(qualified.size<MIN_DAYS || qualified.last().date<today.minusDays(3)) return null
        val baseline=band(qualified)
        val h=history.groupBy { it.date }.mapValues { (_,w)->w.singleOrNull()?.let(::features) }
        val matched=qualified.mapNotNull { d->h[d.date]?.let { Matched(d,it) } }
        var validation: GridWeatherValidation?=null
        var accepted=false
        if(matched.size>=MIN_WEATHER_TRAIN+HOLDOUT) {
            val train=matched.dropLast(HOLDOUT);val held=matched.takeLast(HOLDOUT)
            // Only exact counter boundaries are targets for the model comparison.
            if(held.all { it.day.lower==it.day.upper }) {
                val predictions=held.map { analog(train,it.f) }
                if(predictions.all { it!=null }) {
                    val plain=band(train.map { it.day }).typicalKwh
                    val baseMae=held.map { abs(it.day.typical/100-plain) }.average()
                    val weatherMae=held.zip(predictions).map { (m,p)->abs(m.day.typical/100-p!!.typicalKwh) }.average()
                    validation=GridWeatherValidation(HOLDOUT,baseMae,weatherMae)
                    accepted=baseMae-weatherMae>=0.10 && weatherMae<=baseMae*0.85
                }
            }
        }
        val forecasts=future.groupBy { it.date }
        val results=WeatherPolicy.dates(today).map { date ->
            val target=forecasts[date]?.singleOrNull()?.let(::features)
            val candidate=if(accepted && target!=null) analog(matched,target) else null
            // Weather may shift the central scenario, but cannot narrow the plain historical
            // range. Add held-out error to the analog scenario as a further planning margin.
            val adjusted=candidate?.let { b->
                val margin=validation!!.weatherMaeKwh
                GridUseBand(minOf(baseline.lowKwh,(b.lowKwh-margin).coerceAtLeast(0.0)),
                    b.typicalKwh,maxOf(baseline.highKwh,b.highKwh+margin))
            }
            GridUsePrediction(date,baseline,adjusted)
        }
        return GridUseForecast(qualified.size,qualified.last().date,results,validation,matched.size)
    }
}
