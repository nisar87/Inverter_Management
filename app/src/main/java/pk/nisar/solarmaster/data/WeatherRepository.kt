package pk.nisar.solarmaster.data

import java.time.LocalDate
import java.time.LocalDateTime
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.db.History

data class WeatherSnapshot(val predictions: List<SolarPrediction> = emptyList(), val hours: List<WeatherHour> = emptyList(), val fetchedAt: Long = 0, val calibration: Calibration? = null, val error: String? = null, val siteKey: String = "", val accuracy: ForecastAccuracySummary? = null, val demand: DemandDayForecast? = null, val demandComparison: SolarDemandComparison? = null, val gridForecast: GridForecastSnapshot? = null, val todayWeather: WeatherDay? = null)

object WeatherRepository {
    val state = MutableStateFlow(WeatherSnapshot())
    private const val ARCHIVE_VIEW = "weather_archive_view_v1"
    private data class ArchiveMemo(val raw:String,val view:WeatherArchiveView)
    @Volatile private var archiveMemo:ArchiveMemo?=null
    private val client = OkHttpClient.Builder().callTimeout(25, TimeUnit.SECONDS).followRedirects(false).build()
    private val daily = "shortwave_radiation_sum,temperature_2m_min,temperature_2m_max,rain_sum,wind_speed_10m_max,sunshine_duration,sunrise,sunset,weather_code"
    private val hourly = "temperature_2m,shortwave_radiation,cloud_cover,rain,direct_radiation,diffuse_radiation"
    fun site(): SolarSite? = if (!Store.b("weather_consent", false)) null else SolarSite(Store.lat.toDouble(), Store.lon.toDouble(), Store.panelW / 1000.0).takeIf { it.valid && key(it) == Store.s("weather_confirmed_site","") }
    fun key(s: SolarSite) = "${s.latitude}|${s.longitude}|${s.panelKw}"
    /** Site consent and coordinates are written together; old cached predictions become invalid. */
    @Synchronized fun confirmSite(lat: Double, lon: Double, confirmed: Boolean) {
        val next = SolarSite(lat,lon,Store.panelW/1000.0)
        require(next.valid) { "Invalid installation coordinates or panel capacity" }
        val previous = Store.s("weather_confirmed_site","")
        Store.set("weather_consent",false)
        Store.set("lat",lat.toFloat()); Store.set("lon",lon.toFloat())
        val actual = SolarSite(Store.lat.toDouble(),Store.lon.toDouble(),Store.panelW/1000.0)
        val signature = key(actual)
        if (previous.isNotBlank() && previous != signature) {
            clearArchiveView()
            Store.set("weather_training_from",MeterAccounting.date(System.currentTimeMillis()).toString())
            ForecastAuditRepository.clear()
            GridForecastAuditRepository.clear()
            SunsetPathAuditRepository.clear()
        }
        Store.set("weather_confirmed_site",signature)
        Store.set("weather_consent",confirmed)
        state.value = WeatherSnapshot()
    }

    @Synchronized fun disable() {
        Store.set("weather_consent",false)
        clearArchiveView()
        ForecastAuditRepository.clear()
            GridForecastAuditRepository.clear()
            SunsetPathAuditRepository.clear()
        for (kind in listOf("forecast","archive")) {
            Store.quiet("weather_${kind}_json","")
            Store.quiet("weather_${kind}_site","")
            Store.quiet("weather_${kind}_time",0L)
        }
        state.value = WeatherSnapshot()
    }

    /** One immutable generation, published as one preference value. Readers do
     * not wait for refresh's monitor or access Room. In particular MeterRepository
     * may call this while its Room transaction is open. Acquiring that monitor
     * could deadlock against refresh querying Room. Legacy cache is republished
     * on the first normal refresh after upgrade, not read from torn keys. */
    fun historicalWeather(now:Long):List<WeatherDay> = try {
        val s=site()
        if(s==null)emptyList() else {
            val raw=Store.s(ARCHIVE_VIEW,"")
            if(raw.isBlank() || raw.length>2_100_000)emptyList() else {
                val memo=archiveMemo?.takeIf{it.raw==raw} ?: run {
                    val envelope=JSONObject(raw)
                    val view=WeatherArchiveView(envelope.getString("site"),envelope.getLong("at"),
                        days(envelope.getString("payload")).toList())
                    ArchiveMemo(raw,view).also{archiveMemo=it}
                }
                val selected=memo.view.select(key(s),now,trainingStart(MeterAccounting.date(now)))
                if(site()!=s || Store.s(ARCHIVE_VIEW,"")!=raw)emptyList() else selected
            }
        }
    } catch (_:Exception){emptyList()}

    private fun clearArchiveView(){
        Store.quiet(ARCHIVE_VIEW,"")
        archiveMemo=null
    }

    /** Called by the serialized refresh only, after validation. The existing
     * on-disk request cache remains the acquisition cache; this is its reader view. */
    private fun publishArchive(s:SolarSite,at:Long,payload:String,rows:List<WeatherDay>){
        if(site()!=s || !ProductAnalysis.allowed())return
        if(payload.isBlank() || rows.isEmpty() || at<=0){clearArchiveView();return}
        val raw=JSONObject().put("site",key(s)).put("at",at).put("payload",payload).toString()
        if(raw.length>2_100_000)return
        if(Store.s(ARCHIVE_VIEW,"")!=raw)Store.quiet(ARCHIVE_VIEW,raw)
        archiveMemo=ArchiveMemo(raw,WeatherArchiveView(key(s),at,rows.toList()))
    }

    private fun trainingStart(today: LocalDate): LocalDate =
        maxOf(today.minusDays(60),runCatching { LocalDate.parse(Store.s("weather_training_from","")) }.getOrDefault(today.minusDays(60)))

    private fun request(s: SolarSite, archive: Boolean, today: LocalDate): String {
        val url = (if (archive) "https://archive-api.open-meteo.com/v1/archive" else "https://api.open-meteo.com/v1/forecast").toHttpUrl().newBuilder()
            .addQueryParameter("latitude", s.latitude.toString()).addQueryParameter("longitude", s.longitude.toString())
            .addQueryParameter("timezone", "Asia/Karachi").addQueryParameter("daily", daily)
            .addQueryParameter("temperature_unit", "celsius").addQueryParameter("wind_speed_unit", "kmh")
        if (archive) url.addQueryParameter("start_date", trainingStart(today).toString()).addQueryParameter("end_date", today.minusDays(7).toString())
        else url.addQueryParameter("forecast_days", "7").addQueryParameter("hourly", hourly)
        require(DeviceLinkRepository.vendorAllowed()) { "Master vendor permission unavailable" }
        client.newCall(Request.Builder().url(url.build()).build()).execute().use { response ->
            check(response.isSuccessful) { "Weather service unavailable (HTTP ${response.code})" }
            val body = response.body ?: error("Weather response missing")
            val source = body.source()
            source.request(1_000_001)
            check(source.buffer.size <= 1_000_000) { "Weather response too large" }
            return source.readUtf8()
        }
    }
    private fun JSONObject.number(k: String, i: Int): Double? = optJSONArray(k)?.optDouble(i)?.takeIf { it.isFinite() }
    private fun JSONObject.time(k: String, i: Int): LocalDateTime? = runCatching { LocalDateTime.parse(getJSONArray(k).getString(i)) }.getOrNull()
    fun days(text: String): List<WeatherDay> {
        val root = JSONObject(text)
        require(root.optInt("utc_offset_seconds",-1) == 18000)
        val d = root.getJSONObject("daily")
        val u = root.getJSONObject("daily_units")
        require(u.optString("shortwave_radiation_sum") == "MJ/m²" && u.optString("temperature_2m_min") == "°C" && u.optString("temperature_2m_max") == "°C" && u.optString("rain_sum") == "mm")
        val times = d.getJSONArray("time")
        require(times.length() in 1..90)
        return (0 until times.length()).map { i ->
            WeatherDay(LocalDate.parse(times.getString(i)), d.number("shortwave_radiation_sum",i), d.number("temperature_2m_min",i),
                d.number("temperature_2m_max",i), d.number("rain_sum",i), d.number("wind_speed_10m_max",i),
                d.number("sunshine_duration",i)?.div(3600), d.time("sunrise",i), d.time("sunset",i), d.number("weather_code",i)?.toInt())
        }.also { require(it.zipWithNext().all { (a,b) -> b.date == a.date.plusDays(1) }) }
    }
    fun hours(text: String): List<WeatherHour> {
        val root = JSONObject(text)
        val h = root.optJSONObject("hourly") ?: return emptyList()
        val u = root.getJSONObject("hourly_units")
        require(u.optString("temperature_2m") == "°C" && u.optString("shortwave_radiation") == "W/m²" && u.optString("cloud_cover") == "%")
        val times = h.getJSONArray("time")
        require(times.length() in 1..168)
        // Optional components: used only when present with the expected unit and a full-length array; otherwise ignored.
        fun component(k: String): Boolean = h.optJSONArray(k)?.length() == times.length() && u.optString(k) == "W/m²"
        val hasDirect = component("direct_radiation")
        val hasDiffuse = component("diffuse_radiation")
        fun plausible(v: Double?) = v?.takeIf { it in 0.0..1500.0 }
        return (0 until times.length()).map { i -> WeatherHour(LocalDateTime.parse(times.getString(i)), h.number("temperature_2m",i),
            h.number("shortwave_radiation",i), h.number("cloud_cover",i), h.number("rain",i),
            if (hasDirect) plausible(h.number("direct_radiation",i)) else null,
            if (hasDiffuse) plausible(h.number("diffuse_radiation",i)) else null) }
    }
    /** IO thread only. Requests are capped independently of inverter polling, including failed attempts. */
    @Synchronized fun refresh(force: Boolean = false, now: Long = System.currentTimeMillis()): WeatherSnapshot {
        if (!DeviceLinkRepository.vendorAllowed()) return state.value // No request on a secondary; display is separately authority-gated.
        if (!ProductAnalysis.allowed()) return WeatherSnapshot(error = "Awaiting the master's forecast; local refresh is not authorized.").also { state.value = it }
        val s = site() ?: return WeatherSnapshot(error = "Confirm installation location to enable weather").also { state.value = it }
        val today = MeterAccounting.date(now)
        val signature = key(s)
        var warning: String? = null
        fun cache(kind: String, interval: Long, archive: Boolean): Pair<String,Long> {
            val matches = Store.s("weather_${kind}_site", "") == signature
            val last = if (matches) Store.l("weather_${kind}_time",0) else 0L
            val maxAge = if (archive) 7L*86_400_000 else WeatherPolicy.MAX_AGE_MS
            val old = if (matches && last > 0 && now-last in 0..maxAge) Store.s("weather_${kind}_json","") else ""
            val attempt = Store.l("weather_${kind}_attempt",0)
            val due = !matches || now-last !in 0 until interval
            if (due && (attempt == 0L || now-attempt >= interval)) {
                Store.quiet("weather_${kind}_attempt",now)
                try {
                    require(ProductAnalysis.allowed() && DeviceLinkRepository.vendorAllowed()) { "Master authority unavailable" }
                    val fresh = request(s,archive,today)
                    val parsed = days(fresh)
                    if (!archive) {
                        require(parsed.map { it.date } == listOf(today) + WeatherPolicy.dates(today))
                        require(hours(fresh).size == 168)
                    }
                    require(site() == s && ProductAnalysis.allowed() && DeviceLinkRepository.mayRunAutonomous()) { "Installation settings or authority changed" }
                    Store.quiet("weather_${kind}_json",fresh)
                    Store.quiet("weather_${kind}_site",signature)
                    Store.quiet("weather_${kind}_time",now)
                    return fresh to now
                } catch (e: Exception) { warning = "Weather update unavailable; showing cached data when available" }
            }
            return old to if (old.isBlank()) 0L else last
        }
        return try {
            val (forecast, fetched) = cache("forecast", 3600_000L, false)
            val points = History.forecastSamples(MeterAccounting.startOf(trainingStart(today))/60000, MeterAccounting.startOf(today)/60000)
            val harvest = SolarForecast.harvestDays(points,s.panelKw)
            val (archive,archiveAt) = if (!trainingStart(today).isAfter(today.minusDays(7))) cache("archive",24*3600_000L,true) else "" to 0L
            val archiveRows = if(archive.isBlank()) emptyList() else days(archive)
            publishArchive(s,archiveAt,archive,archiveRows)
            val historical = archiveRows.filter { it.date in trainingStart(today)..today.minusDays(1) }
            val model = SolarForecast.calibrate(harvest,historical,s.panelKw,today)
            val earlyHours=if(forecast.isBlank())emptyList() else runCatching{hours(forecast)}.getOrDefault(emptyList())
            val seedTable=CalibrationSeed.parseTable(Store.s("calibration_month_table",""))
            val forecastDays=if(forecast.isBlank())emptyList() else days(forecast).map{SolarForecast.withHourlyRadiation(it,earlyHours)}
            val todayWeather=forecastDays.firstOrNull{it.date==today}
            val predictions = forecastDays.filter { it.date in today.plusDays(1)..today.plusDays(6) }
                .map { SolarForecast.predict(it,s.panelKw,model,today,seedTable) }
            val completedAt = System.currentTimeMillis()
            val accuracy = if (MeterAccounting.date(completedAt)==today) runCatching {
                ForecastAuditRepository.update(s,predictions,points,fetched,completedAt)
            }.getOrNull() else null
            if (site() != s || !ProductAnalysis.allowed()) WeatherSnapshot(error="Installation settings or authority changed") else {
                val hourlyRows=if(forecast.isBlank()) emptyList() else hours(forecast)
                val demand=runCatching { DailyDemandRepository.forecast(s,now) }.getOrNull()
                val comparison=if(demand!=null && WeatherPolicy.fresh(fetched,now)) predictions.firstOrNull { it.date==demand.date }
                    ?.let { SolarDayPlanning.plan(it,hourlyRows) }?.let { DailyDemandPlanning.compare(demand,it) } else null
                if(site()!=s || !ProductAnalysis.allowed()) WeatherSnapshot(error="Installation settings or authority changed")
                else {
                    val grid=runCatching { GridForecastRepository.forecast(s,now,historical,
                        if(WeatherPolicy.fresh(fetched,now)) predictions.map { it.weather } else emptyList(),fetched) }.getOrNull()
                    if(site()!=s || !ProductAnalysis.allowed()) WeatherSnapshot(error="Installation settings or authority changed")
                    else WeatherSnapshot(predictions,hourlyRows,fetched,model,warning,signature,accuracy,demand,comparison,grid,todayWeather)
                }
            }
        } catch (e: Exception) { WeatherSnapshot(error="Weather or calibration data unavailable") }.also { if(ProductAnalysis.allowed() && DeviceLinkRepository.mayRunAutonomous())state.value = it }
    }
}
