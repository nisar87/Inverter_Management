package pk.nisar.solarmaster.core

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.ceil

/** Inverter-output AC demand only. Never whole-house grid import or inferred pump energy. */
data class DemandMinute(val minute: Long, val watts: Double?)
data class NightWindow(val startMinute: Long, val endMinute: Long) {
    val minutes: Int get() = (endMinute - startMinute).toInt()
}
data class DemandRange(val lowW: Double, val typicalW: Double, val highW: Double, val nights: Int)
data class NightDemandProfile(val nights: Int, val lowestCoveragePct: Double, val overall: DemandRange,
                              val halfHours: Map<Int, DemandRange>)
data class NightDemandForecast(val fromMinute: Long, val toMinute: Long, val lowKwh: Double,
                               val typicalKwh: Double, val highKwh: Double, val nights: Int,
                               val fallbackMinutes: Int)

/** Learn demand from completed local nights only, not a running average polluted by daytime loads.
 * Ranges are engineering scenarios: per-slot historical percentiles, not statistical guarantees.
 * Missing intervals are never presented as measured zero. Incomplete nights are rejected; small gaps
 * widen the scenario using the configured plausible load limit. No network, settings or commands.
 */
object NightDemand {
    const val LOOKBACK_NIGHTS = 28
    const val MIN_NIGHTS = 7
    const val MIN_SLOT_NIGHTS = 5
    const val MIN_COVERAGE = 0.95
    const val MAX_MISSING_RUN = 5
    private val zone = ZoneId.of("Asia/Karachi")

    /** Approximate sunset to next sunrise at the confirmed installation, independent of the phone timezone.
     * Extreme-latitude/polar cases are intentionally unsupported by this planning approximation. */
    fun window(date: LocalDate, lat: Double, lon: Double): NightWindow? {
        if (!lat.isFinite() || lat !in -60.0..60.0 || !lon.isFinite() || lon !in -180.0..180.0) return null
        val next = date.plusDays(1)
        val sunset = SunTimes.of(date, lat, lon, zone).second
        val sunrise = SunTimes.of(next, lat, lon, zone).first
        val start = date.atTime(sunset).atZone(zone).toEpochSecond() / 60
        val end = next.atTime(sunrise).atZone(zone).toEpochSecond() / 60
        return NightWindow(start, end).takeIf { it.minutes in 180..1200 }
    }

    fun nextWindow(nowMinute: Long, lat: Double, lon: Double): NightWindow? {
        val date = Instant.ofEpochSecond(nowMinute * 60).atZone(zone).toLocalDate()
        val previous = window(date.minusDays(1), lat, lon)
        return if (previous != null && nowMinute in previous.startMinute until previous.endMinute) previous
               else window(date, lat, lon)
    }

    private fun slot(minute: Long): Int {
        val t = Instant.ofEpochSecond(minute * 60).atZone(zone).toLocalTime()
        return t.hour * 2 + t.minute / 30
    }
    private class Totals {
        var expected = 0
        var covered = 0
        var wattMinutes = 0.0
        fun add(watts: Double?) { expected++; if (watts != null) { covered++; wattMinutes += watts } }
        val coverage get() = if (expected == 0) 0.0 else covered.toDouble() / expected
        fun scenario(limit: Double): Triple<Double, Double, Double> = Triple(
            wattMinutes / expected, wattMinutes / covered,
            (wattMinutes + (expected - covered) * limit) / expected)
    }
    private fun percentile(v: List<Double>, p: Double): Double {
        val sorted = v.sorted()
        val i = (ceil(sorted.size * p).toInt() - 1).coerceIn(0, sorted.lastIndex)
        return sorted[i]
    }
    private fun distribution(v: List<Triple<Double, Double, Double>>): DemandRange {
        val mid = percentile(v.map { it.second }, 0.5)
        return DemandRange(minOf(mid, percentile(v.map { it.first }, 0.2)), mid,
            maxOf(mid, percentile(v.map { it.third }, 0.8)), v.size)
    }

    fun learn(samples: List<DemandMinute>, windows: List<NightWindow>, nowMinute: Long,
              plausibleMaxW: Double): NightDemandProfile? {
        if (!plausibleMaxW.isFinite() || plausibleMaxW !in 1.0..100_000.0) return null
        val nights = windows.filter { it.minutes in 180..1200 && it.endMinute <= nowMinute &&
            it.startMinute >= nowMinute - (LOOKBACK_NIGHTS + 1L) * 1440 }.distinct().sortedBy { it.startMinute }.takeLast(LOOKBACK_NIGHTS)
        if (nights.zipWithNext().any { (a, b) -> a.endMinute > b.startMinute }) return null
        val readings = samples.filter { it.minute <= nowMinute }.groupBy { it.minute }.mapValues { (_, rows) ->
            rows.singleOrNull()?.watts?.takeIf { it.isFinite() && it in 0.0..plausibleMaxW }
        }
        val all = mutableListOf<Triple<Double, Double, Double>>()
        val perSlot = mutableMapOf<Int, MutableList<Triple<Double, Double, Double>>>()
        var minCoverage = 1.0
        for (night in nights) {
            val total = Totals(); val bins = mutableMapOf<Int, Totals>()
            var missing = 0; var maxMissing = 0
            for (minute in night.startMinute until night.endMinute) {
                val a = readings[minute]; val b = readings[minute + 1]
                val watts = if (a != null && b != null) (a + b) / 2 else null
                if (watts == null) { missing++; maxMissing = maxOf(maxMissing, missing) } else missing = 0
                total.add(watts); bins.getOrPut(slot(minute)) { Totals() }.add(watts)
            }
            if (total.coverage < MIN_COVERAGE || maxMissing > MAX_MISSING_RUN) continue
            minCoverage = minOf(minCoverage, total.coverage)
            all += total.scenario(plausibleMaxW)
            for ((i, t) in bins) if (t.expected >= 10 && t.coverage >= MIN_COVERAGE)
                perSlot.getOrPut(i) { mutableListOf() }.add(t.scenario(plausibleMaxW))
        }
        if (all.size < MIN_NIGHTS) return null
        return NightDemandProfile(all.size, minCoverage * 100, distribution(all),
            perSlot.filterValues { it.size >= MIN_SLOT_NIGHTS }.mapValues { distribution(it.value) })
    }

    /** Remaining night when after sunset, otherwise the upcoming complete night. Sparse seasonal edge slots
     * use the whole-night distribution and explicitly expose how many minutes relied on that fallback. */
    fun forecast(profile: NightDemandProfile, window: NightWindow, nowMinute: Long): NightDemandForecast? {
        val start = maxOf(window.startMinute, nowMinute)
        if (window.minutes !in 180..1200 || start >= window.endMinute || profile.nights < MIN_NIGHTS) return null
        var low = 0.0; var mid = 0.0; var high = 0.0; var fallback = 0
        for (m in start until window.endMinute) {
            val bin = profile.halfHours[slot(m)] ?: profile.overall.also { fallback++ }
            low += bin.lowW; mid += bin.typicalW; high += bin.highW
        }
        return NightDemandForecast(start, window.endMinute, low / 60_000, mid / 60_000,
            high / 60_000, profile.nights, fallback)
    }
}

enum class BackupFeasibility { FULL_BANK_SHORTFALL, CURRENT_CHARGE_SHORTFALL, POSSIBLY_COVERED, UNCERTAIN, CHARGE_UNKNOWN }
data class NightBatteryAssessment(val outcome: BackupFeasibility, val fullBankLowKwh: Double,
    val fullBankHighKwh: Double, val currentLowKwh: Double?, val currentHighKwh: Double?,
    val typicalRequiredPct: Double, val highRequiredPct: Double)

/** Flooded-bank sensitivity model, not measured capacity or manufacturer limits. The owner-selected reserve
 * stays untouched. Nominal-capacity and efficiency assumptions are explicit, and required charge can exceed
 * 100% rather than being silently clamped. No control path uses this advisory result. */
object NightBatteryPlanning {
    const val LOW_CAPACITY_FACTOR = 0.65
    const val HIGH_CAPACITY_FACTOR = 1.0
    const val LOW_EFFICIENCY = 0.80
    const val HIGH_EFFICIENCY = 0.95
    const val TYPICAL_CAPACITY_FACTOR = 0.85
    const val TYPICAL_EFFICIENCY = 0.88

    fun assess(demand: NightDemandForecast, bankWh: Double, reservePct: Double,
               charge: ReserveEstimate?, nowMinute: Long): NightBatteryAssessment? {
        if (!bankWh.isFinite() || bankWh !in 1.0..1_000_000.0 || reservePct !in 0.0..90.0 ||
            !demand.lowKwh.isFinite() || !demand.typicalKwh.isFinite() || !demand.highKwh.isFinite() ||
            demand.lowKwh < 0 || demand.typicalKwh < demand.lowKwh || demand.highKwh < demand.typicalKwh) return null
        val lowBank = bankWh / 1000 * LOW_CAPACITY_FACTOR * LOW_EFFICIENCY
        val highBank = bankWh / 1000 * HIGH_CAPACITY_FACTOR * HIGH_EFFICIENCY
        val fullLow = lowBank * (100 - reservePct) / 100
        val fullHigh = highBank * (100 - reservePct) / 100
        val c = charge?.takeIf { nowMinute - it.minute in 0..2 && it.lowPct in 0.0..100.0 &&
            it.highPct in it.lowPct..100.0 && it.percent in it.lowPct..it.highPct &&
            it.uncertaintyPct in 0.0..30.0 && it.highPct - it.lowPct <= 30.0 }
        val low = c?.let { lowBank * (it.lowPct - reservePct).coerceAtLeast(0.0) / 100 }
        val high = c?.let { highBank * (it.highPct - reservePct).coerceAtLeast(0.0) / 100 }
        val outcome = when {
            demand.lowKwh > fullHigh -> BackupFeasibility.FULL_BANK_SHORTFALL
            low == null || high == null -> BackupFeasibility.CHARGE_UNKNOWN
            demand.lowKwh > high -> BackupFeasibility.CURRENT_CHARGE_SHORTFALL
            low >= demand.highKwh -> BackupFeasibility.POSSIBLY_COVERED
            else -> BackupFeasibility.UNCERTAIN
        }
        val typicalBank = bankWh / 1000 * TYPICAL_CAPACITY_FACTOR * TYPICAL_EFFICIENCY
        return NightBatteryAssessment(outcome, fullLow, fullHigh, low, high,
            reservePct + 100 * demand.typicalKwh / typicalBank,
            reservePct + 100 * demand.highKwh / lowBank)
    }
}
