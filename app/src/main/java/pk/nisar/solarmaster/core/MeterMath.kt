package pk.nisar.solarmaster.core

/** Pure meter arithmetic (no Android, no storage) so it can be unit tested. */
object MeterMath {
    /** Units the house can still use per day on a meter to stay under [limit] until the next reading. */
    fun dailyBudget(limit: Double, used: Double, daysLeft: Double): Double =
        if (daysLeft <= 0.0) 0.0 else ((limit - used) / daysLeft).coerceAtLeast(0.0)

    /**
     * Days on which meter [m] will be the one counting until the next reading. [schedule] holds the meter the calendar
     * assigns to each remaining day, today first; [todayLeft] is the part of today still to come (0..1).
     */
    fun assignedDays(schedule: List<Int>, m: Int, todayLeft: Double): Double =
        schedule.withIndex().sumOf { (i, who) -> if (who != m) 0.0 else if (i == 0) todayLeft.coerceIn(0.0, 1.0) else 1.0 }

    /**
     * Calibrates the water-pump estimate from a real meter reading. [appCounted] is what the app
     * showed for the meter, [real] what the meter itself showed, both since the last reading.
     * The difference is spread over the days this meter was actually in use ([cycleDays]); the result is a new pump figure per
     * month, clamped to a sane range so one wrong typing cannot ruin the numbers.
     */
    fun calibratedPump(currentPerMonth: Double, appCounted: Double, real: Double, cycleDays: Double): Double {
        if (cycleDays <= 0.0) return currentPerMonth
        val perDay = (real - appCounted) / cycleDays
        return (currentPerMonth + perDay * 30.0).coerceIn(0.0, 60.0)
    }

    /** Meter on course to pass the limit: projected units reach [limit]. */
    fun willPass(projected: Double, limit: Double) = projected >= limit

    /** Together two meters allow only twice the limit per cycle. */
    fun totalOnCourse(projected0: Double, projected1: Double, limit: Double) = projected0 + projected1 > 2 * limit
}
