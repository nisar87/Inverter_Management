package pk.nisar.solarmaster.core

import pk.nisar.solarmaster.data.Store

/** Highest panel voltage per day and ever. The text helpers are pure so they can be tested. */
object PvMax {
    /** Log lines "date|volts", newest first, at most [keep] days. */
    fun update(log: String, date: String, v: Double, keep: Int = 120): String {
        val lines = log.lines().filter { it.isNotBlank() }.toMutableList()
        val top = lines.firstOrNull()?.split("|")
        if (top != null && top.size == 2 && top[0] == date) {
            if (v > (top[1].toDoubleOrNull() ?: 0.0)) lines[0] = "$date|${"%.1f".format(java.util.Locale.US, v)}"
        } else lines.add(0, "$date|${"%.1f".format(java.util.Locale.US, v)}")
        return lines.take(keep).joinToString("\n")
    }

    fun parse(log: String): List<Pair<String, Double>> = log.lines().mapNotNull {
        val p = it.split("|")
        val v = p.getOrNull(1)?.toDoubleOrNull() ?: return@mapNotNull null
        p[0] to v
    }

    /** Highest value in the log and the day it happened. */
    fun best(log: List<Pair<String, Double>>): Pair<String, Double>? = log.maxByOrNull { it.second }

    fun record(v: Double) {
        if (v <= 0 || !Store.ready) return
        val today = java.time.LocalDate.now().toString()
        val cur = Store.s("pv_max_log", "")
        val next = update(cur, today, v)
        if (next != cur) Store.quiet("pv_max_log", next)
        if (v > Store.f("pv_max_ever", 0f)) { Store.set("pv_max_ever", v.toFloat()); Store.quiet("pv_max_ever_date", today) }
    }
}
