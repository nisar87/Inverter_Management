package pk.nisar.solarmaster.data

import android.os.SystemClock
import pk.nisar.solarmaster.core.*

data class SunsetSnapshot(val configuration:String,val generatedAt:Long,val charge:ReserveEstimate,
    val readiness:SunsetReadiness)

/** Reuse the existing battery history, current anchored estimate, cached weather and learned
 * night demand. No new data query, vendor request or scheduled worker. No control use. */
internal object SunsetReadinessRepository {
    private data class Cache(val key:String,val mono:Long,val at:Long,val charge:ReserveEstimate,
        val snapshot:SunsetSnapshot?)
    private var cache:Cache?=null
    private const val CACHE_MS=5*60_000L
    private fun key(p:SystemProfile,anchor:BatteryAnchor,weather:WeatherSnapshot,site:SolarSite)=
        listOf(BatteryRepository.profileKey(p),anchor.minute,p.reservePct,p.bankV,p.capAh,
            Store.loadGeneration(),WeatherRepository.key(site),Store.s("weather_training_from",""),
            weather.fetchedAt).joinToString("|")
    private fun close(a:ReserveEstimate,b:ReserveEstimate)=
        kotlin.math.abs(a.percent-b.percent)<=2 && kotlin.math.abs(a.lowPct-b.lowPct)<=2 &&
            kotlin.math.abs(a.highPct-b.highPct)<=2

    fun current(s:SunsetSnapshot?,p:SystemProfile,anchor:BatteryAnchor?,charge:ReserveEstimate?,now:Long):SunsetReadiness? {
        if(s==null || anchor==null || !ProductAnalysis.allowed() || !SunsetReadinessPlanning.validCharge(charge,now/60_000L) ||
            now-s.generatedAt !in 0..CACHE_MS || s.readiness.sunsetMinute<=now/60_000L)return null
        val site=WeatherRepository.site() ?:return null
        val weather=WeatherRepository.state.value
        if(weather.siteKey!=WeatherRepository.key(site) || !WeatherPolicy.fresh(weather.fetchedAt,now) ||
            key(p,anchor,weather,site)!=s.configuration || !close(s.charge,charge!!))return null
        return s.readiness
    }

    @Synchronized fun refresh(p:SystemProfile,anchor:BatteryAnchor?,charge:ReserveEstimate?,
                              night:NightPlan?,samples:List<BatteryMinute>,now:Long):SunsetSnapshot? {
        if(!ProductAnalysis.allowed() || !p.isFlooded || anchor==null || night?.status!=NightPlanStatus.READY ||
            !NightPlanningRepository.isCurrent(night,p,now) || !SunsetReadinessPlanning.validCharge(charge,now/60_000L)){
            cache=null;return null
        }
        val site=WeatherRepository.site() ?:return null
        val weather=WeatherRepository.state.value
        val day=weather.todayWeather ?:return null
        val demand=night.demand ?:return null
        val today=MeterAccounting.date(now)
        if(weather.siteKey!=WeatherRepository.key(site) || !WeatherPolicy.fresh(weather.fetchedAt,now) ||
            day.date!=today || demand.fromMinute<=now/60_000L){cache=null;return null}
        val baseKey=key(p,anchor,weather,site)
        // Night demand is also part of the cache input; no stale comparison after model changes.
        val cacheKey="$baseKey|${demand.fromMinute}|${demand.toMinute}|${demand.lowKwh}|${demand.typicalKwh}|${demand.highKwh}"
        val mono=SystemClock.elapsedRealtime()
        val c=charge!!
        cache?.let{
            if(it.key==cacheKey && mono-it.mono in 0 until CACHE_MS && now-it.at in 0 until CACHE_MS &&
                close(it.charge,c))return it.snapshot
        }
        val from=Store.s("weather_training_from","").let{
            if(it.isBlank())today.minusDays(SunsetReadinessPlanning.HISTORY_DAYS)
            else runCatching{java.time.LocalDate.parse(it)}.getOrNull() ?:return null
        }
        val readiness=SunsetReadinessPlanning.assess(c,demand,day,WeatherRepository.historicalWeather(now),
            samples,p.bankV,p.capAh,p.reservePct,now/60_000L,from)
        if(!ProductAnalysis.allowed() || WeatherRepository.site()!=site ||
            key(SystemProfile.current(),anchor,WeatherRepository.state.value,site)!=baseKey){cache=null;return null}
        val result=readiness?.let{SunsetSnapshot(baseKey,now,c,it)}
        cache=Cache(cacheKey,mono,now,c,result)
        return result
    }
}
