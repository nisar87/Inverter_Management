package pk.nisar.solarmaster.core

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import pk.nisar.solarmaster.data.Store
import pk.nisar.solarmaster.service.ActionReceiver
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.min

/**
 * Two electricity meters share the house. Each meter keeps its own unit counter which
 * resets on the meter-reading date (27th/28th). Switching meters (1st / 15th) only changes
 * which meter is counting; it never resets a counter.
 */
object MeterEngine {
    data class Forecast(val avgPerDay: Double, val projected: Double, val crossDate: LocalDate?)

    private val zone: ZoneId get() = ZoneId.systemDefault()
    private val dFmt = DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH)
    fun fmt(d: LocalDate): String = d.format(dFmt)

    fun ensureInit() {
        if (Store.activeMeter < 0) Store.addSwitch(System.currentTimeMillis(), scheduledMeter(LocalDate.now()))
    }

    /** Which meter the calendar says should be in use on this date. */
    fun scheduledMeter(d: LocalDate): Int {
        val a = Store.switchDayA; val b = Store.switchDayB; val day = d.dayOfMonth
        return if (a <= b) { if (day in a until b) 0 else 1 } else { if (day in b until a) 1 else 0 }
    }

    fun activeMeter(): Int = if (Store.activeMeter >= 0) Store.activeMeter else scheduledMeter(LocalDate.now())
    fun pendingSwitch(): Boolean = scheduledMeter(LocalDate.now()) != activeMeter()

    fun confirmSwitch(to: Int) {
        if (to != activeMeter()) Store.addSwitch(System.currentTimeMillis(), to)
        Store.quiet("last_reminder_slot", "")
    }

    private fun meterAt(ms: Long, log: List<Pair<Long, Int>>): Int =
        log.lastOrNull { it.first <= ms }?.second
            ?: scheduledMeter(java.time.Instant.ofEpochMilli(ms).atZone(zone).toLocalDate())

    /** (share of the day's energy, share of the 24h day) that meter [m] was in use on [d]. */
    private fun split(d: LocalDate, m: Int, log: List<Pair<Long, Int>>): Pair<Double, Double> {
        val start = d.atStartOfDay(zone).toInstant().toEpochMilli()
        val dayEnd = d.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val end = min(dayEnd, System.currentTimeMillis())
        if (end <= start) return 0.0 to 0.0
        var cur = meterAt(start, log); var t = start; var mine = 0L
        for ((ts, mm) in log) {
            if (ts <= start) continue
            if (ts >= end) break
            if (cur == m) mine += ts - t
            t = ts; cur = mm
        }
        if (cur == m) mine += end - t
        return mine.toDouble() / (end - start) to mine.toDouble() / 86_400_000.0
    }

    private fun scheduledReading(today: LocalDate): LocalDate {
        var ym = YearMonth.from(today)
        var d = ym.atDay(min(Store.readingDay, ym.lengthOfMonth()))
        if (d.isAfter(today)) { ym = ym.minusMonths(1); d = ym.atDay(min(Store.readingDay, ym.lengthOfMonth())) }
        return d
    }

    /** First day of the current billing cycle (the last meter reading). */
    fun cycleStart(today: LocalDate = LocalDate.now()): LocalDate {
        val sched = scheduledReading(today)
        val ov = Store.l("reading_override", -1)
        if (ov >= 0) {
            val o = LocalDate.ofEpochDay(ov)
            if (!o.isAfter(today) && !o.isBefore(sched.minusDays(5))) return o
        }
        return sched
    }

    fun nextReading(today: LocalDate = LocalDate.now()): LocalDate {
        val cs = cycleStart(today)
        var ym = YearMonth.from(cs).plusMonths(1)
        var d = ym.atDay(min(Store.readingDay, ym.lengthOfMonth()))
        if (java.time.temporal.ChronoUnit.DAYS.between(cs, d) > 40) {
            ym = ym.minusMonths(1); d = ym.atDay(min(Store.readingDay, ym.lengthOfMonth()))
        }
        if (!d.isAfter(today)) d = d.plusMonths(1)
        return d
    }

    /** Daily units that keep meter [m] under the limit until the next reading. */
    fun budget(m: Int): Double? {
        val today = LocalDate.now()
        val end = nextReading(today)
        val schedule = generateSequence(today) { it.plusDays(1) }.takeWhile { it.isBefore(end) }.map { scheduledMeter(it) }.toList()
        val days = MeterMath.assignedDays(schedule, m, 1 - LocalTime.now().toSecondOfDay() / 86400.0)
        return if (days <= 0.0) null else MeterMath.dailyBudget(Store.limit.toDouble(), units(m), days)
    }

    /** Days (with fractions) that meter [m] has actually been the one counting in this cycle. */
    fun daysInUse(m: Int): Double {
        val today = LocalDate.now()
        val log = Store.switchLog()
        var d = cycleStart(today); var sum = 0.0
        while (!d.isAfter(today)) { sum += split(d, m, log).second; d = d.plusDays(1) }
        return sum
    }

    /** Adds the real reading to the log and tunes the pump estimate from the gap to what the app counted. */
    fun logReading(m: Int, real: Double) {
        val counted = units(m) - adjust(m)
        val days = daysInUse(m)
        val log = Store.s("reading_log", "")
        val line = "${LocalDate.now()}|$m|%.1f|%.1f".format(Locale.ENGLISH, counted, real)
        Store.set("reading_log", (listOf(line) + log.lines().filter { it.isNotBlank() }).take(24).joinToString("\n"))
        if (days >= 7.0) Store.set("pump_month", MeterMath.calibratedPump(Store.pumpPerMonth.toDouble(), counted, real, days).toFloat())
    }

    fun readingLog(): List<List<String>> = Store.s("reading_log", "").lines().filter { it.isNotBlank() }.map { it.split("|") }

    fun markReadToday() { Store.set("reading_override", LocalDate.now().toEpochDay()) }

    private fun adjKey(m: Int, cs: LocalDate) = "adjust_${m}_$cs"
    fun adjust(m: Int): Float = Store.f(adjKey(m, cycleStart()), 0f)
    fun setAdjust(m: Int, v: Float) = Store.set(adjKey(m, cycleStart()), v)

    private val pumpPerDay: Double get() = Store.pumpPerMonth / 30.0

    /** Units counted against meter [m] in the current billing cycle, including the pump estimate. */
    fun units(m: Int): Double {
        val today = LocalDate.now()
        val cs = cycleStart(today)
        val log = Store.switchLog()
        var u = 0.0
        var d = cs
        synchronized(Store) {
            while (!d.isAfter(today)) {
                val (ef, tf) = split(d, m, log)
                u += (Store.days[d.toString()]?.gridUnits ?: 0.0) * ef + pumpPerDay * tf
                d = d.plusDays(1)
            }
        }
        return (u + adjust(m)).coerceAtLeast(0.0)
    }

    fun forecast(m: Int): Forecast {
        val today = LocalDate.now()
        // CP1-04: the forward estimate is a model, so it learns only from days of the current inverter (or confirmed ones).
        val trusted = Store.trustedDayMap()
        val recent = (1..7).mapNotNull { trusted[today.minusDays(it.toLong()).toString()]?.gridUnits }
        val avg = (if (recent.isNotEmpty()) recent.average() else (trusted[today.toString()]?.gridUnits ?: 0.0)) + pumpPerDay
        val limit = Store.limit.toDouble()
        var u = units(m)
        var cross: LocalDate? = if (u >= limit) today else null
        if (activeMeter() == m) {
            val elapsed = LocalTime.now().toSecondOfDay() / 86400.0
            u += avg * (1 - elapsed)
            if (cross == null && u >= limit) cross = today
        }
        var d = today.plusDays(1)
        val end = nextReading(today)
        while (d.isBefore(end)) {
            if (scheduledMeter(d) == m) { u += avg; if (cross == null && u >= limit) cross = d }
            d = d.plusDays(1)
        }
        return Forecast(avg, u, cross)
    }


    // GAP-20: the legacy check() (unit warnings by a pump-estimate allowance) had no callers and was removed; the meter ledger
    // (MeterRepository / MeterLedger) is the only budget path.

}
