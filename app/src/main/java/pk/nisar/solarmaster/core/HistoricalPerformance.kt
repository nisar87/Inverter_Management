package pk.nisar.solarmaster.core

import java.time.LocalDate

/** Distinct measurement domains: inverter output, PV and battery DC. These are NOT grid import. */
data class PerformanceMinute(val minute: Long, val pvW: Double?, val outputW: Double?,
    val batteryV: Double?, val chargeA: Double?, val dischargeA: Double?)
data class EnergyObservation(val kwh: Double?, val coveredMinutes: Int, val expectedMinutes: Int,
    val largestMissingRun: Int) {
    val coveragePct: Double get() = if (expectedMinutes > 0) coveredMinutes * 100.0 / expectedMinutes else 0.0
    val complete: Boolean get() = coveredMinutes == expectedMinutes && expectedMinutes > 0
    val nearComplete: Boolean get() = coveragePct >= 99.0 && largestMissingRun <= 5 && kwh != null
}
data class PerformanceDay(val date: LocalDate, val solar: EnergyObservation, val output: EnergyObservation,
    val batteryCharge: EnergyObservation, val batteryDischarge: EnergyObservation,
    val peakSolarW: Double?, val peakOutputW: Double?, val minBatteryV: Double?)
data class PerformanceSummary(val from: LocalDate, val through: LocalDate, val days: List<PerformanceDay>,
    val solar: EnergyObservation, val output: EnergyObservation, val batteryCharge: EnergyObservation,
    val batteryDischarge: EnergyObservation, val peakSolarW: Double?, val peakOutputW: Double?,
    val minBatteryV: Double?)

/** Adjacent measured intervals only. Duplicate timestamps are ambiguous and invalidated, gaps are never
 * interpolated, and the next midnight is used only as an endpoint, not as extra energy. */
object HistoricalPerformance {
    private class Accumulator {
        var covered = 0
        var run = 0
        var gap = 0
        var wattMinutes = 0.0
        fun add(a: Double?, b: Double?) {
            if (a != null && b != null) {
                covered++
                wattMinutes += (a + b) / 2
                run = 0
            } else {
                run++
                gap = maxOf(gap, run)
            }
        }
        fun observation(expected: Int) = EnergyObservation(
            if (covered == 0) null else wattMinutes / 60_000, covered, expected, gap)
    }
    private data class Values(val solar: Double?, val output: Double?, val voltage: Double?,
        val charge: Double?, val discharge: Double?)
    private fun checked(v: Double?, upper: Double) = v?.takeIf { it.isFinite() && it in 0.0..upper }
    private fun values(s: PerformanceMinute, pvLimitW: Double, loadLimitW: Double, bankV: Double): Values {
        val voltage = s.batteryV?.takeIf { it.isFinite() && it in bankV * 0.7..bankV * 1.5 }
        val charge = checked(s.chargeA, 500.0)
        val discharge = checked(s.dischargeA, 500.0)
        val validDc = voltage != null && charge != null && discharge != null && !(charge > 2 && discharge > 2)
        return Values(checked(s.pvW, pvLimitW), checked(s.outputW, loadLimitW), voltage,
            if (validDc) voltage!! * charge!! else null, if (validDc) voltage!! * discharge!! else null)
    }

    fun analyze(samples: List<PerformanceMinute>, from: LocalDate, through: LocalDate, today: LocalDate,
                pvLimitW: Double, loadLimitW: Double, bankV: Double): PerformanceSummary? {
        val length = java.time.temporal.ChronoUnit.DAYS.between(from, through) + 1
        if (length !in 1L..60L || !through.isBefore(today) ||
            !pvLimitW.isFinite() || pvLimitW !in 1.0..150_000.0 ||
            !loadLimitW.isFinite() || loadLimitW !in 1.0..150_000.0 || bankV !in 6.0..120.0) return null
        val first = MeterAccounting.startOf(from) / 60_000
        val end = MeterAccounting.startOf(through.plusDays(1)) / 60_000
        // The date range is already limited to 60 days. A dense minute index
        // bounds auxiliary storage regardless of input order or duplicate count.
        // A second (or later) row permanently invalidates that endpoint.
        val slots = (end-first+1).toInt()
        val readings = arrayOfNulls<Values>(slots)
        val seen = BooleanArray(slots)
        for (sample in samples) {
            if (sample.minute !in first..end) continue
            val i = (sample.minute-first).toInt()
            if (seen[i]) readings[i] = null
            else {
                seen[i] = true
                readings[i] = values(sample,pvLimitW,loadLimitW,bankV)
            }
        }
        val all = List(4) { Accumulator() }
        val days = (0L until length).map { offset ->
            val date = from.plusDays(offset)
            val start = MeterAccounting.startOf(date) / 60_000
            val finish = MeterAccounting.startOf(date.plusDays(1)) / 60_000
            val acc = List(4) { Accumulator() }
            var peakSolar: Double? = null
            var peakOutput: Double? = null
            var minV: Double? = null
            for (m in start until finish) {
                val i = (m-first).toInt()
                val a = readings[i]; val b = readings[i+1]
                // No per-minute temporary lists or boxed timestamp lookup.
                acc[0].add(a?.solar,b?.solar); all[0].add(a?.solar,b?.solar)
                acc[1].add(a?.output,b?.output); all[1].add(a?.output,b?.output)
                acc[2].add(a?.charge,b?.charge); all[2].add(a?.charge,b?.charge)
                acc[3].add(a?.discharge,b?.discharge); all[3].add(a?.discharge,b?.discharge)
                a?.solar?.let { peakSolar = maxOf(peakSolar ?: it, it) }
                a?.output?.let { peakOutput = maxOf(peakOutput ?: it, it) }
                a?.voltage?.let { minV = minOf(minV ?: it, it) }
            }
            val n = (finish - start).toInt()
            PerformanceDay(date, acc[0].observation(n), acc[1].observation(n),
                acc[2].observation(n), acc[3].observation(n), peakSolar, peakOutput, minV)
        }
        val n = (end - first).toInt()
        return PerformanceSummary(from, through, days, all[0].observation(n), all[1].observation(n),
            all[2].observation(n), all[3].observation(n), days.mapNotNull { it.peakSolarW }.maxOrNull(),
            days.mapNotNull { it.peakOutputW }.maxOrNull(), days.mapNotNull { it.minBatteryV }.minOrNull())
    }

    /** Solar-only adapter for retrospective comparison against previously issued forecasts.
     * The same interval accounting is used; unavailable non-PV channels cannot affect PV coverage. */
    fun solarDays(points: List<PvMinute>, from: LocalDate, through: LocalDate, today: LocalDate,
                  pvLimitW: Double): List<PerformanceDay> =
        analyze(points.map { PerformanceMinute(it.minute,it.watts,null,null,null,null) },
            from,through,today,pvLimitW,1.0,24.0)?.days.orEmpty()
}
