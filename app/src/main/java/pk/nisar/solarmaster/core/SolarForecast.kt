package pk.nisar.solarmaster.core

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime

/** A user-confirmed, fixed installation location. Never follow the phone as it moves. */
data class SolarSite(val latitude: Double, val longitude: Double, val panelKw: Double) {
    val valid: Boolean get() = latitude in -90.0..90.0 && longitude in -180.0..180.0 && panelKw in 0.1..100.0
}
data class WeatherDay(val date: LocalDate, val radiationMj: Double?, val minC: Double?, val maxC: Double?,
                      val rainMm: Double?, val windKmh: Double?, val sunshineHours: Double?,
                      val sunrise: LocalDateTime?, val sunset: LocalDateTime?, val code: Int?)
data class WeatherHour(val time: LocalDateTime, val temperatureC: Double?, val radiationWm2: Double?,
                       val cloudPct: Double?, val rainMm: Double?,
                       val directWm2: Double? = null, val diffuseWm2: Double? = null)
data class PvMinute(val minute: Long, val watts: Double?)
data class HarvestDay(val date: LocalDate, val kwh: Double, val coveredMinutes: Int, val largestMissingRun: Int) {
    val usable: Boolean get() = coveredMinutes >= 1367 && largestMissingRun <= 15 && kwh.isFinite() && kwh >= 0
}
data class Calibration(val factor: Double, val days: Int, val validationDays: Int, val validationMaeKwh: Double?)
data class SolarPrediction(val date: LocalDate, val referenceKwh: Double?, val harvestKwh: Double?,
                           val lowKwh: Double?, val highKwh: Double?, val learnedDays: Int, val weather: WeatherDay)

/** Read-only forecasts. No command inputs. Radiation is horizontal, not measured plane-of-array irradiance. */
object SolarForecast {
    const val MIN_LEARN_DAYS = 15
    const val REFERENCE_FACTOR = 0.75  // illustrative engineering assumption, not a site calibration

    fun rawReference(day: WeatherDay, panelKw: Double): Double? =
        day.radiationMj?.takeIf { it.isFinite() && it in 0.0..50.0 && panelKw in 0.1..100.0 }
            ?.let { panelKw * it / 3.6 }

    /** Integrate only adjacent, validated minute pairs. Missing samples never become zero or extrapolated energy. */
    fun harvestDays(points: List<PvMinute>, panelKw: Double): List<HarvestDay> {
        if (panelKw !in 0.1..100.0) return emptyList()
        val limitW = panelKw * 1000 * 1.5
        val groups = points.distinctBy { it.minute }.groupBy {
            Instant.ofEpochSecond(it.minute * 60L).atZone(MeterAccounting.zone).toLocalDate()
        }
        return groups.map { (day, raw) ->
            val start = MeterAccounting.startOf(day) / 60_000L
            val valid = raw.filter { p -> p.watts != null && p.watts.isFinite() && p.watts in 0.0..limitW }
                .sortedBy { it.minute }
            var sum = 0.0
            var minutes = 0
            var longestGap = if (valid.isEmpty()) 1440 else maxOf(
                (valid.first().minute - start).toInt(), (start + 1439 - valid.last().minute).toInt()
            )
            for ((a,b) in valid.zipWithNext()) {
                val gap = b.minute - a.minute
                if (gap == 1L) {
                    sum += (a.watts!! + b.watts!!) / 120_000.0
                    minutes++
                } else longestGap = maxOf(longestGap, (gap-1).toInt())
            }
            HarvestDay(day, sum, minutes, longestGap)
        }.sortedBy { it.date }
    }

    private fun median(values: List<Double>): Double {
        val sorted = values.sorted()
        val n = sorted.size
        return if (n % 2 == 0) (sorted[n/2-1] + sorted[n/2]) / 2 else sorted[n/2]
    }

    /** Match measured harvested kWh to weather on the same complete local day. Latest five days are held out
     * when at least twenty valid days exist. This is retrospective weather-model fit error, not forecast lead-time error. */
    fun calibrate(days: List<HarvestDay>, weather: List<WeatherDay>, panelKw: Double, today: LocalDate): Calibration? {
        val byDate = weather.associateBy { it.date }
        val pairs = days.filter { it.usable && it.date.isBefore(today) }
            .distinctBy { it.date }.sortedBy { it.date }.mapNotNull { day ->
                val raw = byDate[day.date]?.let { rawReference(it, panelKw) } ?: return@mapNotNull null
                if (raw < panelKw * 0.5 || day.kwh / raw !in 0.0..2.0) null else raw to day.kwh
            }.takeLast(45)
        if (pairs.size < MIN_LEARN_DAYS) return null
        val validation = if (pairs.size >= 20) 5 else 0
        val training = pairs.dropLast(validation)
        val factor = median(training.map { (raw, actual) -> actual / raw })
        val mae = if (validation == 0) null else pairs.takeLast(validation).map { (raw, actual) ->
            kotlin.math.abs(raw * factor - actual)
        }.average()
        // Refit after computing the independent retrospective validation metric.
        return Calibration(median(pairs.map { (raw, actual) -> actual / raw }), pairs.size, validation, mae)
    }

    /** Daily horizontal radiation (MJ/m2) from hourly direct + diffuse W/m2, only when all 24 hours of the day
     * carry both finite, plausible components. Otherwise null (caller keeps the existing daily value). */
    fun hourlyRadiationMj(hours: List<WeatherHour>, day: LocalDate): Double? {
        val rows = hours.filter { it.time.toLocalDate() == day }.distinctBy { it.time }
        if (rows.size != 24) return null
        var wh = 0.0
        for (h in rows) {
            val d = h.directWm2 ?: return null
            val f = h.diffuseWm2 ?: return null
            if (!d.isFinite() || !f.isFinite() || d !in 0.0..1500.0 || f !in 0.0..1500.0) return null
            wh += d + f
        }
        return (wh * 3600.0 / 1_000_000.0).takeIf { it in 0.0..50.0 }
    }

    /** Use hourly direct+diffuse radiation only to fill a missing daily value. Existing daily data is never overridden. */
    fun withHourlyRadiation(day: WeatherDay, hours: List<WeatherHour>): WeatherDay {
        if (day.radiationMj != null) return day
        val mj = hourlyRadiationMj(hours, day.date) ?: return day
        return day.copy(radiationMj = mj)
    }

    /** [monthly] is an optional user-supplied month(1..12) -> factor table (see [CalibrationSeed]). It only applies
     * when there is no learned calibration: the harvest estimate is then reference * monthly factor. */
    fun predict(weather: WeatherDay, panelKw: Double, calibration: Calibration?, today: LocalDate,
                monthly: Map<Int, Double> = emptyMap()): SolarPrediction {
        val raw = rawReference(weather, panelKw)
        val reference = raw?.times(REFERENCE_FACTOR)
        val seedFactor = monthly[weather.date.monthValue]?.takeIf { it.isFinite() && it in CalibrationSeed.MIN_FACTOR..CalibrationSeed.MAX_FACTOR }
        val harvest = if (calibration != null) raw?.times(calibration.factor)
            else if (seedFactor != null) reference?.times(seedFactor) else null
        // Explicit planning range, not a statistical confidence interval. Widen with lead time.
        val lead = java.time.temporal.ChronoUnit.DAYS.between(today, weather.date).coerceIn(0, 6)
        val margin = harvest?.let { maxOf(0.3, it * (0.30 + lead * 0.04), (calibration?.validationMaeKwh ?: 0.0) * 1.5) }
        return SolarPrediction(weather.date, reference, harvest,
            if (harvest != null && margin != null) (harvest - margin).coerceAtLeast(0.0) else null,
            if (harvest != null && margin != null) harvest + margin else null, calibration?.days ?: 0, weather)
    }
}
