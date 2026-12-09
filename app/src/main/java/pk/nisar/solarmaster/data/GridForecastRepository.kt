package pk.nisar.solarmaster.data

import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.db.History

/** Source-bound publication; never display an old breaker's estimate after a
 * credential/configuration change, even before the next weather refresh. */
data class GridForecastSnapshot(val forecast:GridUseForecast,val generatedAt:Long,
    val sourceFingerprint:String,val configuration:String,val audit:GridAuditSummary? = null)

/** On the master/standalone weather refresh only, using the existing local Tuya
 * cumulative journal. No extra vendor calls or changes to shared meter tables. */
object GridForecastRepository {
    fun current(snapshot:GridForecastSnapshot?,now:Long):GridUseForecast? {
        if(snapshot==null || !ProductAnalysis.allowed() || now-snapshot.generatedAt !in 0..6L*3600_000L)return null
        val id=Store.tuyaId
        if(id.isBlank() || ProductAnalysis.fingerprint(id)!=snapshot.sourceFingerprint ||
            Store.loadGeneration()!=snapshot.configuration)return null
        return snapshot.forecast
    }
    fun forecast(site: SolarSite,now: Long,history: List<WeatherDay>,future: List<WeatherDay>,weatherAt:Long? = null): GridForecastSnapshot? {
        if(!ProductAnalysis.allowed() || WeatherRepository.site()!=site) return null
        val today=MeterAccounting.date(now)
        val from=maxOf(today.minusDays(GridUsePlanning.LOOKBACK_DAYS.toLong()),
            runCatching { java.time.LocalDate.parse(Store.s("weather_training_from","")) }
                .getOrDefault(today.minusDays(GridUsePlanning.LOOKBACK_DAYS.toLong())))
        if(!from.isBefore(today)) return null
        val configuration=Store.loadGeneration()
        val deviceId=Store.tuyaId
        if(deviceId.isBlank())return null
        val fingerprint=ProductAnalysis.fingerprint(deviceId)
        return try {
            val dao=(History.meterDatabase() ?: return null).meterJournal()
            val source=dao.latest("source") ?: return null
            // Existing journal records one breaker fingerprint; never train on pre-identity rows.
            if(source.periodStart!=fingerprint || source.atMs !in 1..now) return null
            val start=maxOf(source.atMs,MeterAccounting.startOf(from)-GridUsePlanning.BOUNDARY_MS)
            val rows=dao.after(start-1).filter { it.atMs in start..now }.map {
                CounterObservation(it.atMs,it.value,it.meter,it.generation)
            }
            val days=GridUsePlanning.measuredDays(rows,today,now,from)
            val result=GridUsePlanning.forecast(today,days,history,future)
            if(dao.latest("source")!=source || !ProductAnalysis.allowed() ||
                WeatherRepository.site()!=site || Store.loadGeneration()!=configuration || Store.tuyaId!=deviceId) null
            else {
                val completedAt=System.currentTimeMillis()
                if(MeterAccounting.date(completedAt)!=today || completedAt<now ||
                    completedAt-now>5*60_000L)return null
                val eligible=result?.takeIf{WeatherPolicy.fresh(weatherAt ?: 0L,completedAt)}
                    ?:result?.copy(predictions=result.predictions.map{it.copy(weather=null)})
                val audit=runCatching{
                    GridForecastAuditRepository.update(site,fingerprint,source.atMs,configuration,
                        eligible,days,completedAt,weatherAt)
                }.getOrNull()
                if(dao.latest("source")!=source || !ProductAnalysis.allowed() || WeatherRepository.site()!=site ||
                    Store.loadGeneration()!=configuration || Store.tuyaId!=deviceId)return null
                eligible?.let{GridForecastSnapshot(it,completedAt,fingerprint,configuration,audit)}
            }
        } catch (_:Exception) { null }
    }
}
