package pk.nisar.solarmaster.core

import java.time.LocalDate
import java.time.temporal.ChronoUnit

/** Whole-house grid use for one complete local day, hundredths of kWh, taken from the Tuya lifetime counter. */
data class DailyUse(val date: LocalDate, val hundredths: Long)

data class WindowOutlook(val windowEnd: LocalDate, val daysLeft: Int, val usedUpper: Long,
                         val lowEnd: Long, val typicalEnd: Long, val highEnd: Long)

enum class OutlookRisk { UNKNOWN, ON_TRACK, WATCH, CHANGE_SOON, EXCEEDED }

/** What the projection covers. CALENDAR_ONLY means no complete billing window exists, so billing is not projected. */
enum class OutlookScope { NONE, CALENDAR_ONLY, CALENDAR_AND_BILLING }
/** Whether the readings behind the projection are recent and complete enough to reassure. */
enum class DataQuality { GOOD, STALE, SPARSE }

/** Temperature-adjusted projection. [days] is the number of days used for the fit; the fit is an association, not a cause. */
data class AdjustedOutlook(val calendarTypicalEnd: Long?, val billingTypicalEnd: Long?, val hundredthsPerDegree: Double, val rSquared: Double, val days: Int)

data class OutlookInput(val today: LocalDate, val daily: List<DailyUse>,
                        val calendarUsedUpper: Long?, val billingUsedUpper: Long?, val billingEnd: LocalDate?,
                        val otherRemaining: Long?,
                        val nowMs: Long? = null, val lastObservationMs: Long? = null,
                        val historyMeanC: Map<LocalDate, Double> = emptyMap(), val forecastMeanC: Map<LocalDate, Double> = emptyMap())

data class Outlook(val risk: OutlookRisk, val calendar: WindowOutlook?, val billing: WindowOutlook?,
                   val lowDaily: Long?, val typicalDaily: Long?, val highDaily: Long?, val qualifiedDays: Int,
                   val daysToTargetTypical: Int?, val daysToTargetHigh: Int?, val otherMeterDays: Int?,
                   val reasons: List<String>,
                   val scope: OutlookScope = OutlookScope.NONE, val quality: DataQuality = DataQuality.GOOD,
                   val adjusted: AdjustedOutlook? = null)

/**
 * Projects meter allowance from recent whole-house use. It reports a spread taken from recent complete days; it is
 * not a forecast of weather-driven demand and never a guarantee of a billed amount. With too little coverage it
 * stays UNKNOWN rather than extrapolating. Nothing here switches equipment.
 */
object MeterOutlook {
    const val LOOKBACK_DAYS = 14
    const val MIN_DAYS = 5
    const val MIN_RELIABLE_DAYS = 7              // fewer qualified days may warn but never reassure
    const val STALE_MS = 6 * 3_600_000L          // an older counter reading understates use, so it can only escalate
    const val MIN_TEMPERATURE_DAYS = 8
    const val MIN_TEMPERATURE_SPREAD_C = 4.0
    const val MIN_R_SQUARED = 0.25
    const val MAX_BOUNDARY_GAP_MS = 30 * 60_000L

    /** Counter value at [t] by interpolation within one step; null when the neighbours are too far or inconsistent. */
    private fun counterAt(obs: List<CounterObservation>, t: Long): Double? {
        val i = obs.indexOfLast { it.atMs <= t }
        if (i < 0) return null
        val a = obs[i]
        if (a.atMs == t) return a.raw.toDouble()
        val b = obs.getOrNull(i + 1) ?: return null
        if (b.raw < a.raw || b.atMs <= a.atMs) return null
        if (t - a.atMs > MAX_BOUNDARY_GAP_MS || b.atMs - t > MAX_BOUNDARY_GAP_MS) return null
        return a.raw + (b.raw - a.raw) * ((t - a.atMs).toDouble() / (b.atMs - a.atMs))
    }

    /** Complete past days only. A reset, rollback or out-of-order sample inside a day disqualifies that day. */
    fun dailyUse(observations: List<CounterObservation>, today: LocalDate, days: Int = LOOKBACK_DAYS): List<DailyUse> {
        val obs = observations.sortedBy { it.atMs }
        return (1..days).mapNotNull { back ->
            val date = today.minusDays(back.toLong())
            val start = MeterAccounting.startOf(date)
            val end = MeterAccounting.startOf(date.plusDays(1))
            val inside = obs.filter { it.atMs in start..end }
            if (inside.zipWithNext().any { (a, b) -> b.atMs <= a.atMs || b.raw < a.raw }) return@mapNotNull null
            val first = counterAt(obs, start) ?: return@mapNotNull null
            val last = counterAt(obs, end) ?: return@mapNotNull null
            val used = Math.round(last - first)
            if (used < 0) null else DailyUse(date, used)
        }.sortedBy { it.date }
    }

    private fun percentile(sorted: List<Long>, p: Double): Long =
        sorted[(Math.ceil(p * sorted.size).toInt() - 1).coerceIn(0, sorted.size - 1)]

    private fun window(today: LocalDate, end: LocalDate?, used: Long?, low: Long, typical: Long, high: Long): WindowOutlook? {
        if (end == null || used == null || !end.isAfter(today)) return null
        val left = ChronoUnit.DAYS.between(today, end).toInt()
        return WindowOutlook(end, left, used, used + low * left, used + typical * left, used + high * left)
    }

    private data class Fit(val a: Double, val b: Double, val r2: Double, val n: Int)

    /** Least-squares line of daily use against mean temperature; null when the data cannot support one. */
    private fun fit(daily: List<DailyUse>, temps: Map<LocalDate, Double>): Fit? {
        val pts = daily.mapNotNull { d -> temps[d.date]?.takeIf { it.isFinite() && it in -40.0..60.0 }?.let { it to d.hundredths.toDouble() } }
        if (pts.size < MIN_TEMPERATURE_DAYS) return null
        val xs = pts.map { it.first }; val ys = pts.map { it.second }
        if (xs.maxOrNull()!! - xs.minOrNull()!! < MIN_TEMPERATURE_SPREAD_C) return null
        val mx = xs.average(); val my = ys.average()
        val sxx = xs.sumOf { (it - mx) * (it - mx) }; val syy = ys.sumOf { (it - my) * (it - my) }
        if (sxx <= 0.0 || syy <= 0.0) return null
        val sxy = xs.indices.sumOf { (xs[it] - mx) * (ys[it] - my) }
        val b = sxy / sxx
        val r2 = sxy * sxy / (sxx * syy)
        return if (r2 >= MIN_R_SQUARED) Fit(my - b * mx, b, r2, pts.size) else null
    }

    private fun adjustedEnd(today: LocalDate, end: LocalDate?, used: Long?, typical: Long, maxSeen: Long, fit: Fit, forecast: Map<LocalDate, Double>): Long? {
        if (end == null || used == null || !end.isAfter(today)) return null
        var total = used.toDouble()
        var d = today
        while (d.isBefore(end)) {
            val t = forecast[d]?.takeIf { it.isFinite() }
            // Forecast temperature where there is one, the plain typical day beyond the forecast horizon; never negative or absurd.
            total += if (t != null) (fit.a + fit.b * t).coerceIn(0.0, maxSeen * 1.25) else typical.toDouble()
            d = d.plusDays(1)
        }
        return Math.round(total)
    }

    fun evaluate(input: OutlookInput): Outlook {
        val target = MeterLedger.TARGET_HUNDREDTHS
        val ceiling = MeterLedger.CEILING_HUNDREDTHS
        val uses = input.daily.filter { it.date.isBefore(input.today) && it.hundredths >= 0 }.map { it.hundredths }.sorted()
        val used = listOfNotNull(input.calendarUsedUpper, input.billingUsedUpper)
        val exceeded = used.any { it >= target }
        if (uses.size < MIN_DAYS) {
            return Outlook(if (exceeded) OutlookRisk.EXCEEDED else OutlookRisk.UNKNOWN, null, null, null, null, null, uses.size,
                null, null, null,
                listOf(if (exceeded) "This meter has reached its operational allowance." else
                    "Needs $MIN_DAYS complete days of whole-house readings; ${uses.size} qualified so far."),
                OutlookScope.NONE, DataQuality.SPARSE)
        }
        val low = percentile(uses, 0.25); val typical = percentile(uses, 0.5); val high = percentile(uses, 0.8)
        val calendarEnd = input.today.withDayOfMonth(1).plusMonths(1)
        val cal = window(input.today, calendarEnd, input.calendarUsedUpper, low, typical, high)
        val bill = window(input.today, input.billingEnd, input.billingUsedUpper, low, typical, high)
        val windows = listOfNotNull(cal, bill)
        val remaining = used.minOfOrNull { (target - it).coerceAtLeast(0) }
        val reasons = mutableListOf<String>()
        val daysTypical = remaining?.let { if (typical > 0) (it / typical).toInt() else null }
        val daysHigh = remaining?.let { if (high > 0) (it / high).toInt() else null }
        val other = input.otherRemaining?.let { if (typical > 0) (it / typical).toInt() else null }
        if (input.billingUsedUpper != null && input.billingEnd == null) reasons += "The next reading date is unknown, so the billing window is not projected."
        if (input.billingUsedUpper == null) reasons += "No complete billing window; only the calendar window is projected."
        // Weather adjustment may only add caution: a cooler forecast never relaxes a warning.
        val fit = fit(input.daily.filter { it.date.isBefore(input.today) }, input.historyMeanC)
        val maxSeen = uses.last()
        val adjusted = fit?.let {
            val ce = adjustedEnd(input.today, calendarEnd, input.calendarUsedUpper, typical, maxSeen, it, input.forecastMeanC)
            val be = adjustedEnd(input.today, input.billingEnd, input.billingUsedUpper, typical, maxSeen, it, input.forecastMeanC)
            AdjustedOutlook(ce, be, it.b, it.r2, it.n)
        }
        val adjustedWarns = adjusted != null && listOfNotNull(adjusted.calendarTypicalEnd, adjusted.billingTypicalEnd).any { it >= target }
        var risk = when {
            exceeded -> OutlookRisk.EXCEEDED
            windows.isEmpty() -> OutlookRisk.UNKNOWN
            windows.any { it.typicalEnd >= target || it.highEnd >= ceiling } || adjustedWarns -> OutlookRisk.CHANGE_SOON
            windows.any { it.highEnd >= target } -> OutlookRisk.WATCH
            else -> OutlookRisk.ON_TRACK
        }
        if (adjustedWarns && windows.none { it.typicalEnd >= target || it.highEnd >= ceiling })
            reasons += "Forecast temperatures point to higher use than the recent average."
        val stale = input.nowMs != null && (input.lastObservationMs == null || input.nowMs - input.lastObservationMs > STALE_MS || input.lastObservationMs > input.nowMs)
        val quality = if (stale) DataQuality.STALE else if (uses.size < MIN_RELIABLE_DAYS) DataQuality.SPARSE else DataQuality.GOOD
        // Old or thin readings can only understate use, so they may keep a warning but must never produce reassurance.
        if (quality != DataQuality.GOOD && (risk == OutlookRisk.ON_TRACK || risk == OutlookRisk.WATCH)) {
            reasons += if (quality == DataQuality.STALE) "The latest meter reading is old, so no reassurance is given." else
                "Only ${uses.size} complete days are available; at least $MIN_RELIABLE_DAYS are needed before saying the meter is on track."
            risk = OutlookRisk.UNKNOWN
        }
        val scope = when { windows.isEmpty() -> OutlookScope.NONE; bill != null && cal != null -> OutlookScope.CALENDAR_AND_BILLING; else -> OutlookScope.CALENDAR_ONLY }
        when (risk) {
            OutlookRisk.EXCEEDED -> reasons += "Allowance reached. Plan a manual meter change; do not interrupt a running pump to enforce it."
            OutlookRisk.CHANGE_SOON -> reasons += "Typical recent use would pass the allowance before a window ends."
            OutlookRisk.WATCH -> reasons += "Only the higher recent days would pass the allowance."
            else -> {}
        }
        if (risk == OutlookRisk.CHANGE_SOON || risk == OutlookRisk.EXCEEDED) {
            reasons += when {
                other == null -> "The other meter's remaining allowance is not known."
                other >= 2 -> "The other meter has room for about $other days at typical use."
                else -> "The other meter has little room either; both meters are tight."
            }
        }
        return Outlook(risk, cal, bill, low, typical, high, uses.size, daysTypical, daysHigh, other, reasons, scope, quality, adjusted)
    }
}
