package pk.nisar.solarmaster.core

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** All energy amounts are integer hundredths of a kWh. Generation identifies one physical selection interval. */
data class CounterObservation(val atMs: Long, val raw: Long, val meter: Int, val generation: Long)
data class UsageAnchor(val atMs: Long, val periodStart: LocalDate, val used: Long, val uncertain: Long = 0)
data class WindowUsage(val assigned: Long, val uncertain: Long, val complete: Boolean) {
    val upper: Long get() = assigned + uncertain
}
data class MeterAllowance(val calendar: WindowUsage?, val billing: WindowUsage?, val billStart: LocalDate?) {
    val remaining: Long? get() = remaining(MeterLedger.TARGET_HUNDREDTHS)
    /** Remaining below [target]; the budget exception (GAP-07) uses its own ceiling, never above [MeterLedger.CEILING_HUNDREDTHS]. */
    fun remaining(target: Long): Long? {
        val plan = calendar?.takeIf { it.complete } ?: return null
        val bill = billing?.takeIf { it.complete } ?: return null
        return (target.coerceAtMost(MeterLedger.CEILING_HUNDREDTHS) - maxOf(plan.upper, bill.upper)).coerceAtLeast(0)
    }
}

object MeterAccounting {
    val zone: ZoneId = ZoneId.of("Asia/Karachi")
    const val MAX_AGE_MS = 180_000L
    fun date(ms: Long): LocalDate = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()
    fun startOf(d: LocalDate): Long = d.atStartOfDay(zone).toInstant().toEpochMilli()

    /**
     * Observations are chronological. Recover cumulative increments after gaps without inventing allocation.
     * Uncertain increments are reserved against both meters. A reset invalidates the affected window
     * until a new physical reconciliation. A boundary-straddling step is an upper bound, not measured use.
     */
    fun window(meter: Int, observations: List<CounterObservation>, fromMs: Long,
               initial: Long, initialUncertain: Long = 0, requireRecentAnchor: Boolean = true): WindowUsage? {
        if (meter !in 0..1 || initial < 0 || initialUncertain < 0) return null
        val first = observations.indexOfLast { it.atMs <= fromMs }
        if (first < 0) return null
        val baseline = observations[first]
        if (baseline.raw < 0 || (requireRecentAnchor && fromMs - baseline.atMs > MAX_AGE_MS)) return null
        var assigned = initial
        var uncertain = initialUncertain
        var complete = true
        for (i in first + 1 until observations.size) {
            val a = observations[i - 1]; val b = observations[i]
            if (b.atMs <= a.atMs || b.raw < a.raw || a.raw < 0 || b.raw < 0) {
                complete = false
                continue
            }
            val delta = b.raw - a.raw
            if (a.meter in 0..1 && a.meter == b.meter && a.generation > 0 && a.generation == b.generation) {
                if (a.meter == meter) {
                    if (a.atMs < fromMs) uncertain += delta else assigned += delta
                }
            } else uncertain += delta
        }
        return WindowUsage(assigned, uncertain, complete)
    }

    fun allowance(meter: Int, observations: List<CounterObservation>, calendar: UsageAnchor?,
                  bill: UsageAnchor?, now: Long): MeterAllowance {
        val today = date(now)
        val firstOfMonth = today.withDayOfMonth(1)
        val monthStart = startOf(firstOfMonth)
        val readings = observations.filter { it.atMs <= now }
        val plan = when {
            calendar == null || calendar.atMs > now -> null
            calendar.periodStart == firstOfMonth ->
                window(meter, readings, calendar.atMs, calendar.used, calendar.uncertain)
            calendar.periodStart.isBefore(firstOfMonth) && calendar.atMs <= monthStart ->
                window(meter, readings, monthStart, 0, requireRecentAnchor = false)
                    ?.let { w -> if (readings.any { it.atMs >= monthStart }) w else WindowUsage(w.assigned, w.uncertain, false) }   // NEW-06
            else -> null
        }
        // The billing window ends at the next reading date (audit H-3). Bill periods repeat monthly from the saved one, so once a later
        // reading date has passed the old bill no longer counts: the new cycle starts there with nothing used, like the calendar month.
        val live = bill?.takeIf { it.atMs <= now && !it.periodStart.isAfter(today) }
        var cycle = live?.periodStart
        if (live != null) { var k = 1L; while (!live.periodStart.plusMonths(k).isAfter(today) && k < 1200) { cycle = live.periodStart.plusMonths(k); k++ } }
        val billed = live?.let {
            if (cycle == it.periodStart) window(meter, readings, it.atMs, it.used, it.uncertain)
            else {
                // The next reading date is an estimate and real readings move by a few days (audit S-3). Count the days around it as
                // uncertain, not as zero: start 3 days early and reserve everything seen since against both meters until the owner enters the new bill.
                (window(meter, readings, startOf(cycle!!.minusDays(3)), 0, requireRecentAnchor = false)
                    ?: window(meter, readings, startOf(cycle), 0, requireRecentAnchor = false))
                    ?.let { w -> WindowUsage(0, w.assigned + w.uncertain, w.complete && readings.any { it.atMs >= startOf(cycle) }) }   // not complete until a reading after the boundary exists (audit NEW-06)
            }
        }
        return MeterAllowance(plan, billed, cycle ?: bill?.periodStart)
    }

    fun isRecent(at: Long?, now: Long): Boolean = at != null && at > 0 && now - at in 0..MAX_AGE_MS
}
