package pk.nisar.solarmaster.core

import pk.nisar.solarmaster.data.DayUsage
import java.time.LocalDate

/** Units for one period, worked out on the phone from the daily totals the inverter service gave. */
data class LocalPeriod(val loadKwh: Double, val solarKwh: Double, val days: Int) { val hasData get() = days > 0 }

data class LocalUsageNumbers(val today: LocalPeriod, val yesterday: LocalPeriod, val month: LocalPeriod)

object LocalUsage {
    private fun one(d: DayUsage?) = if (d == null) LocalPeriod(0.0, 0.0, 0) else LocalPeriod(d.outLoad, d.pv, 1)

    /** Today, yesterday and the calendar month so far. A missing day is simply not counted. */
    fun compute(days: List<DayUsage>, today: LocalDate): LocalUsageNumbers {
        val byDate = days.associateBy { it.date }
        val month = days.filter { d ->
            val x = runCatching { LocalDate.parse(d.date) }.getOrNull()
            x != null && x.year == today.year && x.month == today.month && !x.isAfter(today)
        }
        return LocalUsageNumbers(
            one(byDate[today.toString()]), one(byDate[today.minusDays(1).toString()]),
            LocalPeriod(month.sumOf { it.outLoad }, month.sumOf { it.pv }, month.size))
    }
}
