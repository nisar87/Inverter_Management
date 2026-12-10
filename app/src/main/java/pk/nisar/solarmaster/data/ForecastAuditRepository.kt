package pk.nisar.solarmaster.data

import org.json.JSONArray
import org.json.JSONObject
import pk.nisar.solarmaster.core.*
import java.time.LocalDate

/** Bounded local issuance ledger, in private app storage. Only anonymous model values and a hashed
 * installation identity are kept, not credentials, raw coordinates or private telemetry.
 * Shared durable storage and trustworthy server-issued timestamps are integration requirements. */
object ForecastAuditRepository {
    private const val PREF = "forecast_issued_v1"
    private fun identity(site: SolarSite) = ProductAnalysis.fingerprint(
        WeatherRepository.key(site)+"|"+Store.loadGeneration()+"|"+Store.s("weather_training_from",""))
    private fun decode(raw: String, key: String): List<IssuedSolarForecast> {
        if (raw.isEmpty()) return emptyList()
        require(raw.length <= 500_000) { "Forecast ledger too large" }
        // Refuse an unreadable ledger rather than silently erasing its issuance history.
        val obj = JSONObject(raw)
        require(obj.getInt("version")==1)
        if (obj.getString("identity")!=key) return emptyList()
        val rows=obj.getJSONArray("rows")
        require(rows.length()<=ForecastAccuracy.MAX_RECORDS)
        return (0 until rows.length()).map { i ->
            val r=rows.getJSONArray(i)
            IssuedSolarForecast(LocalDate.parse(r.getString(0)),r.getLong(1),r.getLong(2),
                r.getInt(3),ForecastKind.valueOf(r.getString(4)),r.getDouble(5),
                if(r.isNull(6)) null else r.getDouble(6),if(r.isNull(7)) null else r.getDouble(7))
        }.also { require(it.all(ForecastAccuracy::valid)) { "Invalid forecast ledger record" } }
    }
    private fun encode(key: String, rows: List<IssuedSolarForecast>): String {
        val a=JSONArray()
        rows.forEach { r ->
            a.put(JSONArray().put(r.date.toString()).put(r.issuedAtMs).put(r.weatherFetchedAtMs)
                .put(r.leadDays).put(r.kind.name).put(r.kwh)
                .put(r.lowKwh ?: JSONObject.NULL).put(r.highKwh ?: JSONObject.NULL))
        }
        return JSONObject().put("version",1).put("identity",key).put("rows",a).toString()
    }

    @Synchronized fun clear() { if (Store.ready) Store.quiet(PREF,"") }

    /** LAI-FINAL-01/03: the calibrated next-day forecasts issued for the current site (empty when none or unreadable). */
    @Synchronized fun issued(): List<IssuedSolarForecast> = runCatching {
        val site = WeatherRepository.site() ?: return emptyList()
        decode(Store.s(PREF, ""), identity(site)).filter { it.leadDays == 1 && it.kind == ForecastKind.CALIBRATED }
    }.getOrDefault(emptyList())

    /** (low forecast issued the day before, measured harvest) for each finished day with both. */
    fun lowVersusMeasured(today: LocalDate): List<Pair<Double, Double>> {
        val measured = Store.daysSnapshot().associate { it.date to it.pv }
        return issued().filter { it.date.isBefore(today) && it.lowKwh != null }.mapNotNull { f -> measured[f.date.toString()]?.takeIf { it.isFinite() && it >= 0 }?.let { f.lowKwh!! to it } }
    }

    /** Called during normal weather refresh, using the already-read PV history. No extra API request or worker. */
    @Synchronized fun update(site: SolarSite, predictions: List<SolarPrediction>, points: List<PvMinute>,
                             weatherFetchedAt: Long, now: Long): ForecastAccuracySummary? {
        if (!ProductAnalysis.allowed() || site != WeatherRepository.site()) return null
        val key=identity(site)
        val existing=decode(Store.s(PREF,""),key)
        if (existing.any { it.issuedAtMs > now }) return null
        val records=ForecastAccuracy.record(existing,predictions,now,weatherFetchedAt)
        val today=MeterAccounting.date(now)
        val ended=records.filter { it.date.isBefore(today) }
        val from=ended.minOfOrNull { it.date }
        val actual=if (from==null) emptyList() else HistoricalPerformance.solarDays(points,
            from,today.minusDays(1),today,site.panelKw*1500)
        val summary=ForecastAccuracy.score(records,actual,today,site.panelKw*1500)
        if (!ProductAnalysis.allowed() || site!=WeatherRepository.site() || identity(site)!=key) return null
        if (records!=existing) Store.quiet(PREF,encode(key,records))
        return summary
    }
}
