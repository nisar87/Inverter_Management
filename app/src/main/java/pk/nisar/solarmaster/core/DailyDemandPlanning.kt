package pk.nisar.solarmaster.core

import java.time.LocalDate
import java.time.LocalDateTime
import kotlin.math.abs
import kotlin.math.ceil

/** Inverter-output AC demand, not the total demand of the house or its grid import. */
data class DemandEnergyBand(val lowKwh: Double, val typicalKwh: Double, val highKwh: Double)
data class DailyDemandProfile(val through: LocalDate, val qualifiedDays: Int, val lowestCoveragePct: Double,
    val daily: DemandEnergyBand, val hours: List<DemandEnergyBand>,
    val validationDays: Int, val validationMaeKwh: Double?)
data class DemandDayForecast(val date: LocalDate, val profile: DailyDemandProfile)
data class SolarDemandHour(val startsAt: LocalDateTime, val demand: DemandEnergyBand,
    val typicalSolarAcKwh: Double, val typicalGapKwh: Double)
data class SolarDemandComparison(val date: LocalDate, val hours: List<SolarDemandHour>,
    val solarAcKwh: Double, val demandKwh: Double, val directSolarGapKwh: Double,
    val hoursWithGap: Int, val conversionFactor: Double)

/** Bounded, deterministic planning with chronological historical qualification.
 * A complete day is a date in the fixed installation timezone; integrate adjacent validated
 * minute endpoints including the next midnight. Duplicate timestamps are ambiguous.
 * Small gaps have an explicit missing-energy scenario: observed energy, mean-rate
 * extrapolation, and observed energy plus missing minutes at the plausible maximum.
 * Percentiles are historical scenario summaries, not statistical confidence intervals.
 * No actuator, network, tariffs, pump attribution or estimated whole-house grid import.
 */
object DailyDemandPlanning {
    const val LOOKBACK_DAYS = 28
    const val MIN_DAYS = 7
    const val MIN_DAY_COVERAGE = 0.95
    const val MAX_GAP = 5
    const val MIN_HOUR_MINUTES = 57
    const val HOLDOUT_DAYS = 5
    const val ILLUSTRATIVE_CONVERSION = 0.90

    private class Total {
        var minutes = 0
        var wattMinutes = 0.0
        fun add(w: Double) { minutes++; wattMinutes += w }
        fun band(expected: Int, limit: Double): DemandEnergyBand {
            val observed = wattMinutes / 60_000.0
            return DemandEnergyBand(observed, observed * expected / minutes,
                observed + (expected - minutes) * limit / 60_000.0)
        }
    }

    private data class Day(val date: LocalDate, val coverage: Double, val daily: DemandEnergyBand,
        val hours: List<DemandEnergyBand?>)

    private fun percentile(v: List<Double>, fraction: Double): Double =
        v.sorted()[(ceil(v.size * fraction).toInt() - 1).coerceIn(0, v.lastIndex)]

    private fun distribution(v: List<DemandEnergyBand>): DemandEnergyBand {
        val mid = percentile(v.map { it.typicalKwh }, 0.5)
        return DemandEnergyBand(minOf(mid, percentile(v.map { it.lowKwh }, 0.2)), mid,
            maxOf(mid, percentile(v.map { it.highKwh }, 0.8)))
    }

    fun learn(samples: List<DemandMinute>, today: LocalDate, nowMinute: Long,
              trainingFrom: LocalDate, plausibleMaxW: Double): DailyDemandProfile? {
        if (plausibleMaxW !in 1.0..100_000.0 ||
            nowMinute < MeterAccounting.startOf(today)/60_000L ||
            nowMinute >= MeterAccounting.startOf(today.plusDays(1))/60_000L) return null
        val from = maxOf(today.minusDays(LOOKBACK_DAYS.toLong()), trainingFrom)
        if (!from.isBefore(today)) return null
        val start = MeterAccounting.startOf(from)/60_000L
        val end = MeterAccounting.startOf(today)/60_000L
        val points = samples.asSequence().filter { it.minute in start..end && it.minute <= nowMinute }
            .groupBy { it.minute }.mapValues { (_, rows) ->
                rows.singleOrNull()?.watts?.takeIf { it.isFinite() && it in 0.0..plausibleMaxW }
            }
        val qualified = mutableListOf<Day>()
        var date = from
        while (date.isBefore(today)) {
            val first = MeterAccounting.startOf(date)/60_000L
            val last = MeterAccounting.startOf(date.plusDays(1))/60_000L
            // The fixed Asia/Karachi installation zone has 24-hour local dates.
            if (last-first != 1440L) return null
            val daily = Total()
            val hours = List(24) { Total() }
            var gap = 0; var longest = 0
            for (i in 0 until 1440) {
                val a = points[first+i]; val b = points[first+i+1]
                if (a == null || b == null) { gap++; longest = maxOf(longest,gap); continue }
                gap = 0
                val w = (a+b)/2.0
                daily.add(w); hours[i/60].add(w)
            }
            val coverage = daily.minutes/1440.0
            if (coverage >= MIN_DAY_COVERAGE && longest <= MAX_GAP) {
                qualified += Day(date,coverage,daily.band(1440,plausibleMaxW),
                    hours.map { if(it.minutes>=MIN_HOUR_MINUTES) it.band(60,plausibleMaxW) else null })
            }
            date=date.plusDays(1)
        }
        if (qualified.size < MIN_DAYS) return null
        val byHour = (0 until 24).map { h ->
            val bins = qualified.mapNotNull { it.hours[h] }
            if (bins.size < MIN_DAYS) return null
            distribution(bins)
        }
        // Score a frozen median trained on earlier days against only fully observed holdouts.
        // Do not turn extrapolated or incomplete actual energy into a validation target.
        val holdout = if (qualified.size >= MIN_DAYS+HOLDOUT_DAYS) qualified.takeLast(HOLDOUT_DAYS) else emptyList()
        val completeHoldout = holdout.filter { it.coverage == 1.0 }
        val validation = if (completeHoldout.isNotEmpty()) {
            val trained = distribution(qualified.dropLast(HOLDOUT_DAYS).map { it.daily }).typicalKwh
            completeHoldout.map { abs(it.daily.typicalKwh-trained) }.average()
        } else null
        return DailyDemandProfile(today.minusDays(1),qualified.size,qualified.minOf { it.coverage }*100,
            distribution(qualified.map { it.daily }),byHour,completeHoldout.size,validation)
    }

    fun tomorrow(profile: DailyDemandProfile, today: LocalDate): DemandDayForecast? =
        if (profile.through == today.minusDays(1) && profile.qualifiedDays >= MIN_DAYS && profile.hours.size == 24)
            DemandDayForecast(today.plusDays(1),profile) else null

    /** Deliberately hypothetical comparison: hourly allocated harvested PV DC × a fixed illustrative
     * conversion factor, against historical typical AC demand, without battery storage or grid-only
     * appliances. Hourly net gaps can hide sub-hour mismatch. Not predicted meter consumption,
     * actual energy flows, equipment capability, a saving, or a controller input. */
    fun compare(demand: DemandDayForecast, solar: SolarDayPlan): SolarDemandComparison? {
        val start = demand.date.atStartOfDay()
        val p = demand.profile
        if (p.through != demand.date.minusDays(2) || p.qualifiedDays < MIN_DAYS ||
            p.hours.size != 24 || solar.hours.size != 24 || solar.harvestKwh == null) return null
        val rows = (0 until 24).map { i ->
            val h = solar.hours[i]
            val b = p.hours[i]
            val harvest = h.harvestKwh?.takeIf { it.isFinite() && it in 0.0..3000.0 } ?: return null
            if (h.startsAt != start.plusHours(i.toLong()) || h.endsAt != h.startsAt.plusHours(1) ||
                !b.highKwh.isFinite() || b.highKwh !in 0.0..100.0 ||
                b.lowKwh !in 0.0..b.highKwh || b.typicalKwh !in b.lowKwh..b.highKwh) return null
            val ac = harvest * ILLUSTRATIVE_CONVERSION
            SolarDemandHour(h.startsAt,b,ac,(b.typicalKwh-ac).coerceAtLeast(0.0))
        }
        return SolarDemandComparison(demand.date,rows,rows.sumOf { it.typicalSolarAcKwh },
            rows.sumOf { it.demand.typicalKwh },rows.sumOf { it.typicalGapKwh },
            rows.count { it.typicalGapKwh > 0.05 },ILLUSTRATIVE_CONVERSION)
    }
}
