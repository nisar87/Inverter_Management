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

data class WeatherSnapshot(val predictions: List<SolarPrediction> = emptyList(), val hours: List<WeatherHour> = emptyList(), val fetchedAt: Long = 0, val calibration: Calibration? = null, val error: String? = null)

object WeatherRepository {
    val state = MutableStateFlow(WeatherSnapshot())
    private val client = OkHttpClient.Builder().callTimeout(25, TimeUnit.SECONDS).followRedirects(false).build()
    private val daily = "shortwave_radiation_sum,temperature_2m_min,temperature_2m_max,precipitation_sum,wind_speed_10m_max,sunshine_duration,sunrise,sunset,weather_code"
    private val hourly = "temperature_2m,shortwave_radiation,cloud_cover,precipitation"
    fun site(): SolarSite? = if (!Store.b("weather_consent", false)) null else SolarSite(Store.lat.toDouble(), Store.lon.toDouble(), Store.panelW / 1000.0).takeIf { it.valid }
    private fun key(s: SolarSite) = "${s.latitude}|${s.longitude}|${s.panelKw}"
    private fun request(s: SolarSite, archive: Boolean, today: LocalDate): String {
        val url = (if (archive) "https://archive-api.open-meteo.com/v1/archive" else "https://api.open-meteo.com/v1/forecast").toHttpUrl().newBuilder()
            .addQueryParameter("latitude", s.latitude.toString()).addQueryParameter("longitude", s.longitude.toString())
            .addQueryParameter("timezone", "Asia/Karachi").addQueryParameter("daily", daily)
            .addQueryParameter("temperature_unit", "celsius").addQueryParameter("wind_speed_unit", "kmh")
        if (archive) url.addQueryParameter("start_date", today.minusDays(60).toString()).addQueryParameter("end_date", today.minusDays(6).toString())
        else url.addQueryParameter("forecast_days", "6").addQueryParameter("hourly", hourly)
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
        val d = JSONObject(text).getJSONObject("daily")
        val times = d.getJSONArray("time")
        require(times.length() in 1..90)
        return (0 until times.length()).map { i ->
            WeatherDay(LocalDate.parse(times.getString(i)), d.number("shortwave_radiation_sum",i), d.number("temperature_2m_min",i),
                d.number("temperature_2m_max",i), d.number("precipitation_sum",i), d.number("wind_speed_10m_max",i),
                d.number("sunshine_duration",i)?.div(3600), d.time("sunrise",i), d.time("sunset",i), d.number("weather_code",i)?.toInt())
        }.distinctBy { it.date }.sortedBy { it.date }
    }
    fun hours(text: String): List<WeatherHour> {
        val h = JSONObject(text).optJSONObject("hourly") ?: return emptyList()
        val times = h.getJSONArray("time")
        require(times.length() in 1..168)
        return (0 until times.length()).map { i -> WeatherHour(LocalDateTime.parse(times.getString(i)), h.number("temperature_2m",i),
            h.number("shortwave_radiation",i), h.number("cloud_cover",i), h.number("precipitation",i)) }
    }
    /** IO thread only. Requests are capped independently of inverter polling, including failed attempts. */
    @Synchronized fun refresh(force: Boolean = false, now: Long = System.currentTimeMillis()): WeatherSnapshot {
        val s = site() ?: return WeatherSnapshot(error = "Confirm installation location to enable weather").also { state.value = it }
        val today = MeterAccounting.date(now)
        val signature = key(s)
        var warning: String? = null
        fun cache(kind: String, interval: Long, archive: Boolean): Pair<String,Long> {
            val matches = Store.s("weather_${kind}_site", "") == signature
            val last = if (matches) Store.l("weather_${kind}_time",0) else 0L
            val old = if (matches) Store.s("weather_${kind}_json","") else ""
            val attempt = Store.l("weather_${kind}_attempt",0)
            val due = !matches || now-last !in 0 until interval || (force && !archive)
            if (due && (attempt == 0L || now-attempt >= if (archive) 3600_000L else 300_000L)) {
                Store.quiet("weather_${kind}_attempt",now)
                try {
                    val fresh = request(s,archive,today)
                    val parsed = days(fresh)
                    if (!archive) require(parsed.any { it.date == today.plusDays(1) })
                    require(site() == s) { "Installation settings changed" }
                    Store.quiet("weather_${kind}_json",fresh)
                    Store.quiet("weather_${kind}_site",signature)
                    Store.quiet("weather_${kind}_time",now)
                    return fresh to now
                } catch (e: Exception) { warning = "Weather update unavailable; showing cached data when available" }
            }
            return old to last
        }
        return try {
            val (forecast, fetched) = cache("forecast", 3600_000L, false)
            val (archive, _) = cache("archive", 24*3600_000L, true)
            val historical = if (archive.isBlank()) emptyList() else days(archive)
            val points = History.forecastSamples(MeterAccounting.startOf(today.minusDays(60))/60000, MeterAccounting.startOf(today)/60000)
            val model = SolarForecast.calibrate(SolarForecast.harvestDays(points,s.panelKw),historical,s.panelKw,today)
            val predictions = if (forecast.isBlank()) emptyList() else days(forecast).filter { it.date in today.plusDays(1)..today.plusDays(5) }
                .map { SolarForecast.predict(it,s.panelKw,model,today) }
            if (site() != s) WeatherSnapshot(error="Installation settings changed") else WeatherSnapshot(predictions, if(forecast.isBlank()) emptyList() else hours(forecast),fetched,model,warning)
        } catch (e: Exception) { WeatherSnapshot(error="Weather or calibration data unavailable") }.also { state.value = it }
    }
}
