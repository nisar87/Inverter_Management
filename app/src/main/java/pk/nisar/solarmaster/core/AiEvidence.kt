package pk.nisar.solarmaster.core

import pk.nisar.solarmaster.data.DayUsage
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.temporal.TemporalAdjusters

/** The kind of report and its period string exactly as the server expects them. */
data class ReportRequest(val kind: String, val period: String)

/**
 * Builds the compact evidence sent to the optional advisor. Only allowlisted numbers and flags, only from periods that
 * have ended, never text, identifiers, locations, bills or device data.
 *
 * Correctness rules:
 *  - A missing measurement is left out. It is never sent as zero, and a day that merely EXISTS is not a measured day:
 *    a record with nothing in it, or with an impossible value, does not count.
 *  - Coverage (days with real measurements / days in the period) is sent with every long report.
 *  - `inverterGridKwh` and `inverterLoadKwh` describe only what the inverter saw. `wholeHouseImportKwh` comes only from the
 *    Tuya whole-house counter and is sent only when every day of the period has a qualified reading. The two are never
 *    added, and estimated pump energy is never added to either.
 */
object AiEvidence {
    // Same fields and daily ranges as the server allowlist (server/ai-advisor.js). A test keeps the two in step.
    val RANGES: Map<String, ClosedFloatingPointRange<Double>> = mapOf(
        "pvKwh" to 0.0..200.0, "inverterLoadKwh" to 0.0..500.0, "inverterGridKwh" to 0.0..500.0, "wholeHouseImportKwh" to 0.0..500.0,
        "batteryMinVolts" to 0.0..70.0, "batteryReservePctLow" to 0.0..100.0, "batteryReservePctHigh" to 0.0..100.0,
        "meterRemainingKwh" to 0.0..500.0, "otherMeterRemainingKwh" to 0.0..500.0,
        "forecastKwhTomorrow" to 0.0..200.0, "forecastKwhRangeLow" to 0.0..200.0, "forecastKwhRangeHigh" to 0.0..200.0,
        "peakDemandW" to 0.0..20000.0, "typicalDemandW" to 0.0..20000.0, "unusualDemandMinutes" to 0.0..1440.0,
        "dataCoveragePct" to 0.0..100.0, "outageMinutes" to 0.0..1440.0)
    val FLAGS = setOf("autoHeldForHeavyLoad", "meterChangeSuggested", "maintenanceOverdue", "forecastCalibrated")
    private val ACCUMULATED = setOf("pvKwh", "inverterLoadKwh", "inverterGridKwh", "wholeHouseImportKwh", "unusualDemandMinutes", "outageMinutes")
    /** Minimum share of days with real measurements, per kind. Matches the server. */
    val MIN_COVERAGE = mapOf("daily" to 100, "weekly" to 70, "monthly" to 80)

    /** Context available to any report; every field is optional and simply left out when unknown. */
    data class Context(val meterRemainingKwh: Double? = null, val otherMeterRemainingKwh: Double? = null,
                       val batteryMinVolts: Double? = null, val reserveLowPct: Double? = null, val reserveHighPct: Double? = null,
                       val forecastTomorrowKwh: Double? = null, val forecastLowKwh: Double? = null, val forecastHighKwh: Double? = null,
                       val meterChangeSuggested: Boolean? = null, val maintenanceOverdue: Boolean? = null, val forecastCalibrated: Boolean? = null,
                       val autoHeldForHeavyLoad: Boolean? = null,
                       /** Qualified whole-house daily counter use, hundredths of a kWh. Null/empty = no ledger. */
                       val wholeHouse: List<DailyUse> = emptyList())

    private fun fits(key: String, v: Double?, days: Int): Boolean {
        val r = RANGES[key] ?: return false
        val hi = if (key in ACCUMULATED) r.endInclusive * days else r.endInclusive
        return v != null && v.isFinite() && v >= r.start && v <= hi
    }

    private fun round(v: Double) = Math.round(v * 100.0) / 100.0
    private fun put(out: MutableMap<String, Any>, key: String, v: Double?, days: Int) { if (fits(key, v, days)) out[key] = round(v!!) }

    /** A day counts only with finite, non-negative numbers and some real activity. All-zero records are what a failed fetch looks like. */
    fun measured(d: DayUsage): Boolean {
        val v = listOf(d.pv, d.pvBatt, d.gridBatt, d.battLoad, d.gridLoad, d.outLoad, d.peakPv, d.peakLoad)
        return v.all { it.isFinite() && it >= 0.0 } && (d.pv > 0.0 || d.outLoad > 0.0 || d.peakLoad > 0.0 || d.peakPv > 0.0)
    }

    private fun context(out: MutableMap<String, Any>, c: Context, days: Int) {
        put(out, "meterRemainingKwh", c.meterRemainingKwh, days); put(out, "otherMeterRemainingKwh", c.otherMeterRemainingKwh, days)
        put(out, "batteryMinVolts", c.batteryMinVolts, days)
        // A contradictory range is not evidence: send neither end.
        val resOk = c.reserveLowPct != null && c.reserveHighPct != null && c.reserveLowPct <= c.reserveHighPct
        if (resOk) { put(out, "batteryReservePctLow", c.reserveLowPct, days); put(out, "batteryReservePctHigh", c.reserveHighPct, days) }
        val f = c.forecastTomorrowKwh; val lo = c.forecastLowKwh; val hi = c.forecastHighKwh
        val fcOk = f != null && lo != null && hi != null && lo <= f && f <= hi
        if (fcOk) { put(out, "forecastKwhTomorrow", f, days); put(out, "forecastKwhRangeLow", lo, days); put(out, "forecastKwhRangeHigh", hi, days) }
        c.meterChangeSuggested?.let { out["meterChangeSuggested"] = it }; c.maintenanceOverdue?.let { out["maintenanceOverdue"] = it }
        c.forecastCalibrated?.let { out["forecastCalibrated"] = it }; c.autoHeldForHeavyLoad?.let { out["autoHeldForHeavyLoad"] = it }
    }

    /**
     * Totals over the days of [wanted] that were really measured. Returns null when coverage is below the minimum for [kind]
     * or there is nothing usable. Sums describe only the measured days, and the coverage figure says so.
     */
    private fun totals(kind: String, days: List<DayUsage>, wanted: List<LocalDate>, c: Context): Map<String, Any>? {
        val byDate = days.groupBy { it.date }
        val ok = wanted.mapNotNull { d -> byDate[d.toString()]?.singleOrNull()?.takeIf { measured(it) } }
        val coverage = ok.size * 100 / wanted.size
        if (coverage < (MIN_COVERAGE[kind] ?: 100)) return null
        val n = wanted.size
        val out = linkedMapOf<String, Any>()
        put(out, "pvKwh", ok.sumOf { it.pv }, n)
        put(out, "inverterLoadKwh", ok.sumOf { it.outLoad }, n)
        put(out, "inverterGridKwh", ok.sumOf { it.gridUnits }, n)
        put(out, "peakDemandW", ok.maxOf { it.peakLoad }, n)
        // Whole-house import only when EVERY day of the period has a qualified counter reading; partial ledgers would understate it.
        val ledger = c.wholeHouse.associateBy { it.date }
        if (wanted.all { ledger[it]?.hundredths?.let { h -> h >= 0 } == true }) put(out, "wholeHouseImportKwh", wanted.sumOf { ledger.getValue(it).hundredths } / 100.0, n)
        put(out, "dataCoveragePct", coverage.toDouble(), n)
        context(out, c, n)
        return out.takeIf { it.keys.any { k -> k != "dataCoveragePct" && k in RANGES } }
    }

    fun daily(day: LocalDate, days: List<DayUsage>, c: Context = Context()): Map<String, Any>? = totals("daily", days, listOf(day), c)

    fun weekly(monday: LocalDate, days: List<DayUsage>, c: Context = Context()): Map<String, Any>? {
        if (monday.dayOfWeek != DayOfWeek.MONDAY) return null
        return totals("weekly", days, (0L..6L).map { monday.plusDays(it) }, c)
    }

    fun monthly(month: YearMonth, days: List<DayUsage>, c: Context = Context()): Map<String, Any>? =
        totals("monthly", days, (1..month.lengthOfMonth()).map { month.atDay(it) }, c)

    /** The newest period of each kind that has already ended, as of [today] (Karachi date). */
    fun latestPeriods(today: LocalDate): List<ReportRequest> {
        val monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).minusWeeks(1)
        return listOf(ReportRequest("daily", today.minusDays(1).toString()), ReportRequest("weekly", monday.toString()),
            ReportRequest("monthly", YearMonth.from(today).minusMonths(1).toString()))
    }

    /** True when the whole period lies before [today]: a day, week or month still in progress is never reported. */
    fun ended(r: ReportRequest, today: LocalDate): Boolean = try {
        when (r.kind) {
            "daily" -> LocalDate.parse(r.period) < today
            "weekly" -> LocalDate.parse(r.period).plusDays(7) <= today
            "monthly" -> YearMonth.parse(r.period).plusMonths(1).atDay(1) <= today
            else -> false
        }
    } catch (e: Exception) { false }

    /** Evidence for one requested period, or null when the period has not ended, is badly formed, or lacks measured days. */
    fun forRequest(r: ReportRequest, days: List<DayUsage>, today: LocalDate, c: Context = Context()): Map<String, Any>? {
        if (!ended(r, today)) return null
        return try {
            when (r.kind) {
                "daily" -> daily(LocalDate.parse(r.period), days, c)
                "weekly" -> weekly(LocalDate.parse(r.period), days, c)
                "monthly" -> monthly(YearMonth.parse(r.period), days, c)
                else -> null
            }
        } catch (e: Exception) { null }
    }
}
