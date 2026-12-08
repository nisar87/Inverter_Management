package pk.nisar.solarmaster.core

/** Pure meter arithmetic (no Android, no storage) so it can be unit tested. */
object MeterMath {
    /** Units the house can still use per day on a meter to stay under [limit] until the next reading. */
    fun dailyBudget(limit: Double, used: Double, daysLeft: Int): Double =
        if (daysLeft <= 0) 0.0 else ((limit - used) / daysLeft).coerceAtLeast(0.0)

    /**
     * Calibrates the water-pump estimate from a real meter reading. [appCounted] is what the app
     * showed for the meter, [real] what the meter itself showed, both since the last reading.
     * The difference is spread over the days of the cycle; the result is a new pump figure per
     * month, clamped to a sane range so one wrong typing cannot ruin the numbers.
     */
    fun calibratedPump(currentPerMonth: Double, appCounted: Double, real: Double, cycleDays: Int): Double {
        if (cycleDays <= 0) return currentPerMonth
        val perDay = (real - appCounted) / cycleDays
        return (currentPerMonth + perDay * 30.0).coerceIn(0.0, 60.0)
    }

    /** Meter on course to pass the limit: projected units reach [limit]. */
    fun willPass(projected: Double, limit: Double) = projected >= limit

    /** Together two meters allow only twice the limit per cycle. */
    fun totalOnCourse(projected0: Double, projected1: Double, limit: Double) = projected0 + projected1 > 2 * limit
}
