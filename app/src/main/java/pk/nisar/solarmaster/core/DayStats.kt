package pk.nisar.solarmaster.core

import pk.nisar.solarmaster.data.Fault
import pk.nisar.solarmaster.data.Status
import pk.nisar.solarmaster.data.Store
import java.util.Locale

/**
 * What one day looked like, built from the status checks: lowest and highest battery voltage, minutes the battery was full,
 * highest panel voltage, temperature and load, and minutes the grid was weak (between the inverter's two grid limits).
 * Used by the advisor and the tuner. Stored as text lines so the logic can be tested without Android.
 */
data class DayStat(
    val date: String, val minV: Double, val maxV: Double, val fullMin: Double,
    val maxPvV: Double, val maxTemp: Double, val maxLoad: Double, val weakGridMin: Double, val samples: Int
) {
    /** The battery counted as full on this day when it stayed full for at least 30 minutes. */
    val reachedFull: Boolean get() = fullMin >= FULL_MIN

    companion object { const val FULL_MIN = 30.0 }
}

object DayStats {
    private const val KEEP = 120
    /** A gap longer than this between two checks is not counted as time spent in any state. */
    const val MAX_GAP_MIN = 20.0

    private fun f(v: Double) = String.format(Locale.US, "%.2f", v)

    /** Line format: date|minV|maxV|fullMin|maxPv|maxTemp|maxLoad|weakGridMin|samples|lastTs. */
    fun update(
        log: String, date: String, ts: Long, battV: Double, full: Boolean, pvV: Double, temp: Double, load: Double, weakGrid: Boolean
    ): String {
        val lines = log.lines().filter { it.isNotBlank() }.toMutableList()
        val top = lines.firstOrNull()?.split("|")
        val cur: List<Double>
        val lastTs: Long
        if (top != null && top.size >= 10 && top[0] == date) {
            cur = top.subList(1, 9).map { it.toDoubleOrNull() ?: 0.0 }
            lastTs = top[9].toLongOrNull() ?: 0L
            lines.removeAt(0)
        } else { cur = listOf(battV, battV, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0); lastTs = 0L }
        val gapMin = if (lastTs > 0 && ts > lastTs) minOf((ts - lastTs) / 60_000.0, MAX_GAP_MIN) else 0.0
        val n = listOf(
            minOf(cur[0], battV),
            maxOf(cur[1], battV),
            cur[2] + if (full) gapMin else 0.0,
            maxOf(cur[3], pvV), maxOf(cur[4], temp), maxOf(cur[5], load),
            cur[6] + if (weakGrid) gapMin else 0.0,
            cur[7] + 1.0
        )
        lines.add(0, listOf(date, f(n[0]), f(n[1]), f(n[2]), f(n[3]), f(n[4]), f(n[5]), f(n[6]), n[7].toInt().toString(), ts.toString()).joinToString("|"))
        return lines.take(KEEP).joinToString("\n")
    }

    fun parse(log: String): List<DayStat> = log.lines().mapNotNull { line ->
        val p = line.split("|")
        if (p.size < 9) null
        else {
            val n = (1..7).map { p[it].toDoubleOrNull() }
            if (n.any { it == null }) null
            else DayStat(p[0], n[0]!!, n[1]!!, n[2]!!, n[3]!!, n[4]!!, n[5]!!, n[6]!!, p[8].toIntOrNull() ?: 0)
        }
    }

    /** Days from [days] (newest first) that fall inside the last [n] calendar days up to and including [today], today excluded. */
    fun lastDays(days: List<DayStat>, today: String, n: Int): List<DayStat> {
        val t = java.time.LocalDate.parse(today)
        val from = t.minusDays(n.toLong()).toString()
        return days.filter { it.date >= from && it.date < today }
    }

    fun record(s: Status) {
        if (!Store.ready || s.stale || s.battVolt < 5.0) return
        val p = SystemProfile.current()
        val full = s.battPct >= 100.0 || s.chargeMode.contains("float", true)
        val weak = s.acKnown && s.acVolt >= p.grid.appLow && s.acVolt < p.grid.upsLow
        val cur = Store.s("day_stats", "")
        val next = update(cur, java.time.LocalDate.now().toString(), System.currentTimeMillis(), s.battVolt, full, s.pvVolt, s.maxTemp, s.loadW, weak)
        Store.quiet("day_stats", next)
    }

    fun all(): List<DayStat> = parse(Store.s("day_stats", ""))
}

/** Vendor fault dates look like "15 April 2025"; stored or typed ones may be ISO. Never compare them as text. */
object FaultDate {
    private val long = java.time.format.DateTimeFormatter.ofPattern("d MMMM yyyy", java.util.Locale.ENGLISH)
    private val short = java.time.format.DateTimeFormatter.ofPattern("d MMM yyyy", java.util.Locale.ENGLISH)
    fun parse(text: String): java.time.LocalDate? {
        val t = text.trim()
        for (f in listOf(long, short)) try { return java.time.LocalDate.parse(t, f) } catch (e: Exception) { }
        return try { java.time.LocalDate.parse(t) } catch (e: Exception) { null }
    }
    /** True when the fault falls on or after [from] and before [to]. An unreadable date never counts. */
    fun inRange(f: Fault, from: java.time.LocalDate, to: java.time.LocalDate): Boolean {
        val d = parse(f.date) ?: return false
        return !d.isBefore(from) && d.isBefore(to)
    }
}

/** Every fault and warning entry the provider has reported, with its date, kept for the advisor and the tuner. */
object FaultLog {
    private const val KEEP = 300
    private const val SEP = '\u001f'

    fun merge(log: String, faults: List<Fault>): String {
        val have = log.lines().filter { it.isNotBlank() }
        val keys = have.map { it.substringBefore("\n") }.toHashSet()
        val added = faults.filter { !it.isGridFail }.map { listOf(it.date, it.start, it.end, it.text.replace(SEP, ' ').replace('\n', ' ')).joinToString(SEP.toString()) }
            .filter { it !in keys }.distinct()
        return (added + have).sortedByDescending { FaultDate.parse(it.substringBefore(SEP)) ?: java.time.LocalDate.MIN }.take(KEEP).joinToString("\n")
    }

    fun parse(log: String): List<Fault> = log.lines().mapNotNull {
        val p = it.split(SEP)
        if (p.size < 4) null else Fault(p[0], p[1], p[2], p[3])
    }

    fun isBatteryLow(f: Fault) = f.text.contains("battery low", true) || f.text.contains("low battery", true) || f.text.contains("(04)")
    fun isOverload(f: Fault) = f.text.contains("overload", true) || f.text.contains("(07)")

    fun add(faults: List<Fault>) { if (Store.ready) Store.quiet("fault_log", merge(Store.s("fault_log", ""), faults)) }
    fun all(): List<Fault> = parse(Store.s("fault_log", ""))
}
