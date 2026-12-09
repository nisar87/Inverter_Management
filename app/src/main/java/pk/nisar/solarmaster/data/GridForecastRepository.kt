package pk.nisar.solarmaster.data

import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.db.History

/** On the master/standalone weather refresh only, using the existing local Tuya
 * cumulative journal. No extra vendor calls or changes to shared meter tables. */
object GridForecastRepository {
    fun forecast(site: SolarSite,now: Long,history: List<WeatherDay>,future: List<WeatherDay>): GridUseForecast? {
        if(!ProductAnalysis.allowed() || WeatherRepository.site()!=site) return null
        val today=MeterAccounting.date(now)
        val from=maxOf(today.minusDays(GridUsePlanning.LOOKBACK_DAYS.toLong()),
            runCatching { java.time.LocalDate.parse(Store.s("weather_training_from","")) }
                .getOrDefault(today.minusDays(GridUsePlanning.LOOKBACK_DAYS.toLong())))
        if(!from.isBefore(today)) return null
        val configuration=Store.loadGeneration()
        return try {
            val dao=(History.meterDatabase() ?: return null).meterJournal()
            val source=dao.latest("source") ?: return null
            // Existing journal records one breaker fingerprint; never train on pre-identity rows.
            if(!source.periodStart.matches(Regex("[0-9a-f]{64}")) || source.atMs !in 1..now) return null
            val start=maxOf(source.atMs,MeterAccounting.startOf(from)-GridUsePlanning.BOUNDARY_MS)
            val rows=dao.after(start-1).filter { it.atMs in start..now }.map {
                CounterObservation(it.atMs,it.value,it.meter,it.generation)
            }
            val days=GridUsePlanning.measuredDays(rows,today,now,from)
            val result=GridUsePlanning.forecast(today,days,history,future)
            if(dao.latest("source")!=source || !ProductAnalysis.allowed() ||
                WeatherRepository.site()!=site || Store.loadGeneration()!=configuration) null else result
        } catch (_:Exception) { null }
    }
}
