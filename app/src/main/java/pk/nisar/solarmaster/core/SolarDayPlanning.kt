package pk.nisar.solarmaster.core

import java.time.LocalDateTime

/** An hourly allocation of the daily forecast, not measured PV or guaranteed appliance headroom. */
data class SolarPlanningHour(val startsAt: LocalDateTime, val endsAt: LocalDateTime,
    val radiationWm2: Double, val referenceKwh: Double?, val harvestKwh: Double?,
    val temperatureC: Double?, val cloudPct: Double?, val rainMm: Double?)
data class SolarPlanningWindow(val startsAt: LocalDateTime, val endsAt: LocalDateTime,
    val meanRadiationWm2: Double, val referenceKwh: Double?, val harvestKwh: Double?)
data class SolarDayPlan(val hours: List<SolarPlanningHour>, val productiveWindow: SolarPlanningWindow?,
    val referenceKwh: Double?, val harvestKwh: Double?)

/**
 * Open-Meteo shortwave radiation is the mean over the preceding hour.
 * A local day uses endpoints 01:00 through the next day's 00:00, never that day's 00:00.
 * Require every hourly endpoint and valid irradiance; do not fill gaps or extrapolate.
 * Distribute the already-issued daily forecast by radiation share. The learned daily
 * harvest factor does not prove the shape of actual harvested production, curtailment,
 * available surplus or whether an appliance can be run safely. The recommended
 * window merely ranks adjacent forecast hours by radiation. Nothing can issue a command.
 */
object SolarDayPlanning {
    const val WINDOW_HOURS = 2
    private const val MIN_WINDOW_RADIATION = 150.0
    private fun valid(v: Double?, low: Double, high: Double) = v?.takeIf { it.isFinite() && it in low..high }
    private fun sumIfKnown(values: List<Double?>): Double? =
        if (values.all { it != null }) values.sumOf { it!! } else null

    fun plan(prediction: SolarPrediction, forecastHours: List<WeatherHour>): SolarDayPlan? {
        val start = prediction.date.atStartOfDay()
        val end = start.plusDays(1)
        if (prediction.weather.date != prediction.date) return null
        val grouped = forecastHours.filter { it.time > start && it.time <= end }.groupBy { it.time }
        val rows = (1L..24L).map { offset ->
            grouped[start.plusHours(offset)]?.singleOrNull() ?: return null
        }
        // Extra off-hour entries in the target window are ambiguous.
        if (grouped.size != 24) return null
        val radiation = rows.map { valid(it.radiationWm2, 0.0, 1600.0) ?: return null }
        val total = radiation.sum()
        val dailyMj = valid(prediction.weather.radiationMj, 0.0, 50.0) ?: return null
        // 1 hourly W/m² mean × 1h = 1 Wh/m²; Wh/m² × 0.0036 = MJ/m².
        // A large inconsistency means the two series cannot be safely combined.
        if (kotlin.math.abs(total * 0.0036 - dailyMj) > maxOf(0.5, dailyMj * 0.20)) return null
        val reference = valid(prediction.referenceKwh, 0.0, 3000.0)
        val harvest = valid(prediction.harvestKwh, 0.0, 3000.0).takeIf { prediction.learnedDays >= SolarForecast.MIN_LEARN_DAYS }
        if (total == 0.0 && (dailyMj != 0.0 || (reference ?: 0.0) > 0.0 || (harvest ?: 0.0) > 0.0)) return null
        fun share(kwh: Double?, rad: Double): Double? =
            kwh?.let { if (total == 0.0) 0.0 else it * rad / total }
        val hours = rows.mapIndexed { i, h ->
            SolarPlanningHour(h.time.minusHours(1), h.time, radiation[i],
                share(reference, radiation[i]), share(harvest, radiation[i]),
                valid(h.temperatureC,-80.0,65.0), valid(h.cloudPct,0.0,100.0), valid(h.rainMm,0.0,500.0))
        }
        // Ties favor the earlier interval. A single bright hour surrounded by darkness
        // is not a two-hour productive window.
        val best = hours.windowed(WINDOW_HOURS).filter { w -> w.all { it.radiationWm2 >= MIN_WINDOW_RADIATION } }
            .maxByOrNull { w -> w.sumOf { it.radiationWm2 } }
        val window = best?.let { w ->
            SolarPlanningWindow(w.first().startsAt,w.last().endsAt,w.map { it.radiationWm2 }.average(),
                sumIfKnown(w.map { it.referenceKwh }),sumIfKnown(w.map { it.harvestKwh }))
        }
        return SolarDayPlan(hours,window,reference,harvest)
    }
}
