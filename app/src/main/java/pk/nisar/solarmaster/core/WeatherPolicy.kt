package pk.nisar.solarmaster.core

import java.time.LocalDate

object WeatherPolicy {
    const val MAX_AGE_MS = 48L * 3600_000
    const val FRESH_AGE_MS = 3L * 3600_000
    fun dates(today: LocalDate) = (1L..6L).map { today.plusDays(it) }
    fun usable(at: Long, now: Long) = at > 0 && now - at in 0..MAX_AGE_MS
    fun fresh(at: Long, now: Long) = at > 0 && now - at in 0..FRESH_AGE_MS
    fun sunnyHours(hours: List<WeatherHour>, day: LocalDate) =
        hours.filter { it.time.toLocalDate() == day && (it.radiationWm2 ?: 0.0) in 150.0..1600.0 }
            .sortedByDescending { it.radiationWm2 }.take(3).sortedBy { it.time }

    fun condition(code: Int?): String = when(code) {
        0 -> "Clear"; 1 -> "Mostly clear"; 2 -> "Partly cloudy"; 3 -> "Overcast"
        45,48 -> "Fog"; 51,53,55,56,57 -> "Drizzle"
        61,63,65,66,67,80,81,82 -> "Rain"
        71,73,75,77,85,86 -> "Snow"
        95,96,99 -> "Thunderstorms"; else -> "Condition unavailable"
    }
}
