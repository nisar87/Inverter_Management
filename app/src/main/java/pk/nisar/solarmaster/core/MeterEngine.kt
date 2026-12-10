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

    private fun changedIntent(ctx: Context): PendingIntent = PendingIntent.getBroadcast(
        ctx, 1, Intent(ctx, ActionReceiver::class.java).setAction(ActionReceiver.METER_CHANGED),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    /** Called regularly: sends unit warnings, the forecast, and meter-change reminders. */
    fun check(ctx: Context) {
        if (!Store.ready) return
        ensureInit()
        val today = LocalDate.now()
        val cs = cycleStart(today)
        val m = activeMeter()
        val other = 1 - m
        val limit = Store.limit
        val u = units(m)
        val fired = Store.setOf("meter_fired")
        fired.removeAll { !it.startsWith("$cs|") }
        var changed = false

        if (AlertEngine.enabled("m_warn")) {
            val levels = Store.warnLevels.split(",").mapNotNull { it.trim().toFloatOrNull() }.sorted()
            val reached = levels.filter { u >= it }
            val newOnes = reached.filter { "$cs|$m|$it" !in fired }
            if (newOnes.isNotEmpty()) {
                reached.forEach { fired.add("$cs|$m|$it") }; changed = true
                val top = newOnes.last()
                val left = limit - units(other)
                val extra = if (top >= limit && left > 5)
                    " ${Store.meterName(other)} still has ${left.toInt()} units free, consider switching now."
                else ""
                Notifier.show(ctx, 60 + m, Notifier.CH_METER, "m_warn",
                    if (top >= limit) "${Store.meterName(m)} crossed ${limit.toInt()} units" else "${Store.meterName(m)} reached ${top.toInt()} units",
                    "Now at %.1f of %d units.%s".format(u, limit.toInt(), extra))
            }
        }

        if (AlertEngine.enabled("m_forecast") && u < limit) {
            val fc = forecast(m)
            val k = "$cs|$m|forecast"
            if (fc.crossDate != null && k !in fired) {
                fired.add(k); changed = true
                Notifier.show(ctx, 62 + m, Notifier.CH_METER, "m_forecast",
                    "${Store.meterName(m)} will cross ${limit.toInt()} units",
                    "At about %.1f units a day it crosses the limit around %s (projected %.0f units).".format(fc.avgPerDay, fmt(fc.crossDate), fc.projected))
            }
        }

        if (AlertEngine.enabled("m_total")) {
            val k = "$cs|total"
            val f0 = forecast(0).projected; val f1 = forecast(1).projected
            val proj = f0 + f1
            if (MeterMath.totalOnCourse(f0, f1, limit.toDouble()) && k !in fired) {
                fired.add(k); changed = true
                Notifier.show(ctx, 65, Notifier.CH_METER, "m_total", "Both meters will pass the limit",
                    "Together the meters are on course for about %.0f units this cycle, but only %d are allowed. Switching meters cannot fix this; only less grid use can.".format(proj, (2 * limit).toInt()))
            }
        }

        if (AlertEngine.enabled("m_read")) {
            val nr = nextReading(today)
            val k = "$cs|read|$today"
            if ((today == nr.minusDays(1)) && k !in fired) {
                fired.add(k); changed = true
                Notifier.show(ctx, 64, Notifier.CH_METER, "m_read", "Meter reading expected",
                    "Reading is usually on the ${Store.readingDay}th. Open the app and tap \"Meter was read today\" when it happens.")
            }
        }
        if (changed) Store.putSet("meter_fired", fired)

        if (pendingSwitch()) {
            if (AlertEngine.enabled("m_change")) {
                val now = LocalDateTime.now()
                for (ts in Store.reminderTimes.split(",")) {
                    val t = try { LocalTime.parse(ts.trim()) } catch (e: Exception) { continue }
                    // a slot is valid for 3 hours after its time (also covers times just after midnight)
                    var slot = now.toLocalDate().atTime(t)
                    if (slot.isAfter(now)) slot = slot.minusDays(1)
                    if (java.time.Duration.between(slot, now).toMinutes() <= 180) {
                        val key = slot.toString()
                        if (Store.s("last_reminder_slot", "") < key) {
                            Store.quiet("last_reminder_slot", key)
                            val to = scheduledMeter(today)
                            Notifier.show(ctx, Notifier.ID_METER_CHANGE, Notifier.CH_METER, "m_change",
                                "Time to change to ${Store.meterName(to)}",
                                "${Store.meterName(m)} is at %.0f units. Switch the changeover to ${Store.meterName(to)}, then tap the button.".format(u),
                                "I changed the meter", changedIntent(ctx))
                        }
                    }
                }
            }
        } else Notifier.cancel(ctx, Notifier.ID_METER_CHANGE)
    }
}
