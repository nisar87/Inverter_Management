package pk.nisar.solarmaster.core

import pk.nisar.solarmaster.data.DayUsage

/** An outage: start time and length, both in milliseconds. */
data class Outage(val start: Long, val durationMs: Long)

data class OutageStats(val count: Int, val totalMin: Long, val longestMin: Long, val avgMin: Long)

data class Trend(val thisWeek: Double, val lastWeek: Double) {
    /** Change in percent, null when there is nothing to compare with. */
    val pct: Double? get() = if (lastWeek > 0.5) (thisWeek - lastWeek) / lastWeek * 100.0 else null
}

/** Pure calculations behind the Insights card (no Android, no storage). */
object Insights {
    /**
     * How long the battery can carry [loadW]. [bankWh] is the whole bank (24 V x Ah), [floorPct] the percentage
     * you do not want to go below, [efficiency] the inverter's own loss. Returns hours, or null when it cannot be told.
     */
    fun backupHours(battPct: Double, loadW: Double, bankWh: Double, floorPct: Double = 20.0, efficiency: Double = 0.85): Double? {
        if (loadW < 20 || battPct <= floorPct) return if (battPct <= floorPct && battPct > 0) 0.0 else null
        return (battPct - floorPct) / 100.0 * bankWh * efficiency / loadW
    }

    /** Today's solar energy against the best day of the last 30 days, in percent. */
    fun solarPerformancePct(todayPv: Double, previousDays: List<Double>): Double? {
        val best = previousDays.maxOrNull() ?: return null
        return if (best <= 1.0) null else (todayPv / best * 100.0)
    }

    /**
     * Energy that came out of the battery as a share of what went in over [days]. A bank that gives back much
     * less than it receives is wearing out. Returns null with too little data.
     */
    fun roundTrip(days: List<DayUsage>): Double? {
        val inKwh = days.sumOf { it.pvBatt + it.gridBatt }
        val out = days.sumOf { it.battLoad }
        return if (inKwh < 20.0) null else out / inKwh
    }

    fun roundTripLabel(r: Double?): String = when {
        r == null -> "Not enough data yet"
        r >= 0.75 -> "Good"
        r >= 0.60 -> "Fair, keep an eye on it"
        else -> "Low. Check the water level and the cells"
    }

    fun outageStats(list: List<Outage>, sinceMs: Long): OutageStats {
        val l = list.filter { it.start >= sinceMs }
        if (l.isEmpty()) return OutageStats(0, 0, 0, 0)
        val mins = l.map { it.durationMs / 60_000 }
        return OutageStats(l.size, mins.sum(), mins.max(), mins.sum() / l.size)
    }

    fun encodeOutages(l: List<Outage>) = l.take(200).joinToString("\n") { "${it.start}|${it.durationMs}" }

    fun decodeOutages(t: String): List<Outage> = t.lines().mapNotNull {
        val p = it.split("|")
        val a = p.getOrNull(0)?.toLongOrNull() ?: return@mapNotNull null
        val b = p.getOrNull(1)?.toLongOrNull() ?: return@mapNotNull null
        Outage(a, b)
    }

    /** Average per day over the last 7 days against the 7 days before them. [values] is oldest first, one per day. */
    fun trend(values: List<Double>): Trend {
        val last = values.takeLast(7)
        val before = values.dropLast(7).takeLast(7)
        return Trend(if (last.isEmpty()) 0.0 else last.average(), if (before.isEmpty()) 0.0 else before.average())
    }
}
