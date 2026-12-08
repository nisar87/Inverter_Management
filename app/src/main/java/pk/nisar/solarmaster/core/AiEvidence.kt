package pk.nisar.solarmaster.core

import pk.nisar.solarmaster.data.DayUsage
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.temporal.TemporalAdjusters

/** The kind of report and its period string exactly as the server expects them. */
data class ReportRequest(val kind: String, val period: String)

/**
 * Builds the compact evidence sent to the optional advisor. Only allowlisted numbers and flags, only from complete
 * periods, never text, identifiers, locations, bills or device data. Values outside their plausible range are dropped,
 * mirroring the server, which checks them again. Nothing here talks to the network.
 */
object AiEvidence {
    // Same fields and daily ranges as the server allowlist (server/ai-advisor.js). A test keeps the two in step.
    val RANGES: Map<String, ClosedFloatingPointRange<Double>> = mapOf(
        "pvKwh" to 0.0..200.0, "loadKwh" to 0.0..500.0, "gridKwh" to 0.0..500.0, "batteryMinVolts" to 0.0..70.0,
        "batteryReservePctLow" to 0.0..100.0, "batteryReservePctHigh" to 0.0..100.0,
        "meterRemainingKwh" to 0.0..500.0, "otherMeterRemainingKwh" to 0.0..500.0,
        "forecastKwhTomorrow" to 0.0..200.0, "forecastKwhRangeLow" to 0.0..200.0, "forecastKwhRangeHigh" to 0.0..200.0,
        "peakDemandW" to 0.0..20000.0, "typicalDemandW" to 0.0..20000.0, "unusualDemandMinutes" to 0.0..1440.0,
        "dataCoveragePct" to 0.0..100.0, "outageMinutes" to 0.0..1440.0)
    val FLAGS = setOf("autoHeldForHeavyLoad", "meterChangeSuggested", "maintenanceOverdue", "forecastCalibrated")
    private val ACCUMULATED = setOf("pvKwh", "loadKwh", "gridKwh", "unusualDemandMinutes", "outageMinutes")

    /** Context available to any report; every field is optional and simply left out when unknown. */
    data class Context(val meterRemainingKwh: Double? = null, val otherMeterRemainingKwh: Double? = null,
                       val batteryMinVolts: Double? = null, val reserveLowPct: Double? = null, val reserveHighPct: Double? = null,
                       val forecastTomorrowKwh: Double? = null, val forecastLowKwh: Double? = null, val forecastHighKwh: Double? = null,
                       val meterChangeSuggested: Boolean? = null, val maintenanceOverdue: Boolean? = null, val forecastCalibrated: Boolean? = null,
                       val autoHeldForHeavyLoad: Boolean? = null)

    private fun fits(key: String, v: Double?, days: Int): Boolean {
        val r = RANGES[key] ?: return false
        val hi = if (key in ACCUMULATED) r.endInclusive * days else r.endInclusive
        return v != null && v.isFinite() && v >= r.start && v <= hi
    }

    private fun round(v: Double) = Math.round(v * 100.0) / 100.0

    private fun put(out: MutableMap<String, Any>, key: String, v: Double?, days: Int) { if (fits(key, v, days)) out[key] = round(v!!) }

    private fun context(out: MutableMap<String, Any>, c: Context, days: Int) {
        put(out, "meterRemainingKwh", c.meterRemainingKwh, days); put(out, "otherMeterRemainingKwh", c.otherMeterRemainingKwh, days)
        put(out, "batteryMinVolts", c.batteryMinVolts, days)
        put(out, "batteryReservePctLow", c.reserveLowPct, days); put(out, "batteryReservePctHigh", c.reserveHighPct, days)
        put(out, "forecastKwhTomorrow", c.forecastTomorrowKwh, days); put(out, "forecastKwhRangeLow", c.forecastLowKwh, days)
        put(out, "forecastKwhRangeHigh", c.forecastHighKwh, days)
        c.meterChangeSuggested?.let { out["meterChangeSuggested"] = it }; c.maintenanceOverdue?.let { out["maintenanceOverdue"] = it }
        c.forecastCalibrated?.let { out["forecastCalibrated"] = it }; c.autoHeldForHeavyLoad?.let { out["autoHeldForHeavyLoad"] = it }
    }

    /** Totals over complete days. [expectedDays] days must all be present, or the period is not reported at all. */
    private fun totals(days: List<DayUsage>, expectedDays: Int, c: Context): Map<String, Any>? {
        if (days.size != expectedDays || days.map { it.date }.toSet().size != expectedDays) return null
        val out = linkedMapOf<String, Any>()
        put(out, "pvKwh", days.sumOf { it.pv }, expectedDays)
        put(out, "loadKwh", days.sumOf { it.outLoad }, expectedDays)
        put(out, "gridKwh", days.sumOf { it.gridUnits }, expectedDays)
        val peak = days.maxOf { it.peakLoad }
        put(out, "peakDemandW", peak, expectedDays)
        context(out, c, expectedDays)
        return out.takeIf { it.keys.any { k -> k in RANGES } }
    }

    fun daily(day: DayUsage?, c: Context = Context()): Map<String, Any>? = day?.let { totals(listOf(it), 1, c) }

    fun weekly(days: List<DayUsage>, monday: LocalDate, c: Context = Context()): Map<String, Any>? {
        if (monday.dayOfWeek != DayOfWeek.MONDAY) return null
        val wanted = (0L..6L).map { monday.plusDays(it).toString() }.toSet()
        return totals(days.filter { it.date in wanted }, 7, c)
    }

    fun monthly(days: List<DayUsage>, month: YearMonth, c: Context = Context()): Map<String, Any>? {
        val n = month.lengthOfMonth()
        val wanted = (1..n).map { month.atDay(it).toString() }.toSet()
        return totals(days.filter { it.date in wanted }, n, c)
    }

    /** The newest complete period of each kind, as of [today] (Karachi date). */
    fun latestPeriods(today: LocalDate): List<ReportRequest> {
        val monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).minusWeeks(1)
        return listOf(ReportRequest("daily", today.minusDays(1).toString()), ReportRequest("weekly", monday.toString()),
            ReportRequest("monthly", YearMonth.from(today).minusMonths(1).toString()))
    }

    /** Evidence for one requested period, or null when the period is incomplete or has no usable numbers. */
    fun forRequest(r: ReportRequest, days: List<DayUsage>, c: Context = Context()): Map<String, Any>? = try {
        when (r.kind) {
            "daily" -> daily(days.firstOrNull { it.date == r.period }, c)
            "weekly" -> weekly(days, LocalDate.parse(r.period), c)
            "monthly" -> monthly(days, YearMonth.parse(r.period), c)
            else -> null
        }
    } catch (e: Exception) { null }
}
