package pk.nisar.solarmaster.data

import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.db.History

/** Called only inside existing hourly forecast refresh, off the UI thread.
 * Reuse a bounded learned profile on repeated screen opens; no new worker or API.
 * Site and measurement configuration changes invalidate it. Legacy provenance
 * is not full installation identity; synchronize authoritative snapshots later. */
object DailyDemandRepository {
    private val sources = setOf("import","live_verified_v2","live_verified_v3")
    private data class Cache(val key: String,val at: Long,val profile: DailyDemandProfile?)
    private var cache: Cache? = null
    private const val CACHE_MS = 60 * 60_000L

    @Synchronized fun forecast(site: SolarSite,now: Long): DemandDayForecast? {
        if (!ProductAnalysis.allowed() || WeatherRepository.site()!=site) { cache=null;return null }
        val today=MeterAccounting.date(now)
        val from=maxOf(today.minusDays(DailyDemandPlanning.LOOKBACK_DAYS.toLong()),
            runCatching { java.time.LocalDate.parse(Store.s("weather_training_from","")) }
                .getOrDefault(today.minusDays(DailyDemandPlanning.LOOKBACK_DAYS.toLong())))
        fun key() = listOf(today,from,WeatherRepository.site()?.let { WeatherRepository.key(it) },
            Store.loadGeneration(),SystemProfile.current().ratedW).joinToString("|")
        val k=key()
        val old=cache
        val profile=if(old!=null && old.key==k && now-old.at in 0 until CACHE_MS) old.profile else {
            val loaded=try {
                val db=History.meterDatabase() ?: return null
                val rows=if(from.isBefore(today)) pk.nisar.solarmaster.data.db.History.household(db,MeterAccounting.startOf(from)/60_000L,
                    MeterAccounting.startOf(today)/60_000L+1) else emptyList()
                DailyDemandPlanning.learn(rows.filter { it.source in sources }.map { DemandMinute(it.minute,it.loadW) },
                    today,now/60_000L,from,SystemProfile.current().ratedW*1.5)
            } catch (_:Exception) { null }
            if(!ProductAnalysis.allowed() || key()!=k) {cache=null;return null}
            cache=Cache(k,now,loaded)
            loaded
        }
        if(!ProductAnalysis.allowed() || key()!=k) return null
        return profile?.let { DailyDemandPlanning.tomorrow(it,today) }
    }
}
