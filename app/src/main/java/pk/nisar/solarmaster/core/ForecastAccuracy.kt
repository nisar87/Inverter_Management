package pk.nisar.solarmaster.core

import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.math.abs

enum class ForecastKind { CALIBRATED, REFERENCE }
data class IssuedSolarForecast(val date: LocalDate, val issuedAtMs: Long, val weatherFetchedAtMs: Long,
    val leadDays: Int, val kind: ForecastKind, val kwh: Double, val lowKwh: Double?, val highKwh: Double?)
data class ForecastScore(val leadDays: Int, val kind: ForecastKind, val count: Int,
    val maeLowKwh: Double, val maeHighKwh: Double, val biasLowKwh: Double, val biasHighKwh: Double,
    val lowestCoveragePct: Double, val inside: Int, val outside: Int, val ambiguous: Int)
data class ForecastAccuracySummary(val issued: Int, val eligibleEnded: Int, val excludedForCoverage: Int,
    val scores: List<ForecastScore>)

/** Prospective audit: preserve the first actually issued prediction per local day, target and model kind.
 * A historical weather reconstruction is not a forecast. Local issuance time is not trusted server time.
 * No MAPE: actual zero production is a legitimate observation. */
object ForecastAccuracy {
    const val RETENTION_DAYS = 60L
    const val MAX_RECORDS = 800
    private fun finiteKwh(v: Double) = v.isFinite() && v in 0.0..10_000.0
    fun valid(r: IssuedSolarForecast): Boolean =
        r.issuedAtMs > 0 && r.weatherFetchedAtMs > 0 &&
            r.issuedAtMs - r.weatherFetchedAtMs in 0..WeatherPolicy.FRESH_AGE_MS &&
            ChronoUnit.DAYS.between(MeterAccounting.date(r.issuedAtMs), r.date) == r.leadDays.toLong() &&
            r.leadDays in 1..6 && finiteKwh(r.kwh) &&
            ((r.lowKwh == null && r.highKwh == null && r.kind == ForecastKind.REFERENCE) ||
                (r.lowKwh != null && r.highKwh != null && r.kind == ForecastKind.CALIBRATED &&
                    finiteKwh(r.lowKwh) && finiteKwh(r.highKwh) && r.lowKwh <= r.kwh && r.kwh <= r.highKwh))
    private fun key(r: IssuedSolarForecast) = Triple(r.date,r.leadDays,r.kind)

    fun record(existing: List<IssuedSolarForecast>, predictions: List<SolarPrediction>,
               issuedAtMs: Long, weatherFetchedAtMs: Long): List<IssuedSolarForecast> {
        // Do not erase a previous record or reissue an old target after a wall-clock rollback.
        if (issuedAtMs <= 0 || existing.any { valid(it) && it.issuedAtMs > issuedAtMs }) return existing
        val today = MeterAccounting.date(issuedAtMs)
        val previous = existing.filter { valid(it) && it.issuedAtMs <= issuedAtMs &&
            it.date in today.minusDays(RETENTION_DAYS)..today.plusDays(6) }
            .sortedBy { it.issuedAtMs }.distinctBy(::key)
        if (!WeatherPolicy.fresh(weatherFetchedAtMs, issuedAtMs)) return previous.takeLast(MAX_RECORDS)
        val new = predictions.mapNotNull { p ->
            val value = p.harvestKwh ?: p.referenceKwh ?: return@mapNotNull null
            val kind = if (p.harvestKwh != null) ForecastKind.CALIBRATED else ForecastKind.REFERENCE
            IssuedSolarForecast(p.date, issuedAtMs, weatherFetchedAtMs,
                ChronoUnit.DAYS.between(today,p.date).toInt(),kind,value,
                if (kind==ForecastKind.CALIBRATED) p.lowKwh else null,
                if (kind==ForecastKind.CALIBRATED) p.highKwh else null).takeIf(::valid)
        }
        return (previous + new).distinctBy(::key).sortedBy { it.issuedAtMs }.takeLast(MAX_RECORDS)
    }

    private data class Comparison(val row: IssuedSolarForecast, val actualLow: Double,
        val actualHigh: Double, val coverage: Double) {
        val biasLow get() = row.kwh - actualHigh
        val biasHigh get() = row.kwh - actualLow
        val maeLow get() = if (biasLow <= 0 && biasHigh >= 0) 0.0 else minOf(abs(biasLow), abs(biasHigh))
        val maeHigh get() = maxOf(abs(biasLow),abs(biasHigh))
        val rangeHit: Int get() {
            val lo = row.lowKwh ?: return -1
            val hi = row.highKwh ?: return -1
            return when { actualLow >= lo && actualHigh <= hi -> 1
                actualHigh < lo || actualLow > hi -> 0
                else -> 2 }
        }
    }
    fun score(records: List<IssuedSolarForecast>, actual: List<PerformanceDay>, today: LocalDate,
              plausiblePvMaxW: Double): ForecastAccuracySummary {
        val rows = records.filter { valid(it) && it.date in today.minusDays(RETENTION_DAYS)..today.plusDays(6) }
            .sortedBy { it.issuedAtMs }.distinctBy(::key)
        val ended = rows.filter { it.date.isBefore(today) }
        val byDate = actual.groupBy { it.date }
        val matched = if (!plausiblePvMaxW.isFinite() || plausiblePvMaxW !in 1.0..150_000.0) emptyList() else ended.mapNotNull { r ->
            val a = byDate[r.date]?.singleOrNull()?.solar ?: return@mapNotNull null
            val observed = a.kwh ?: return@mapNotNull null
            if (!a.nearComplete || a.expectedMinutes != 1440 || a.coveredMinutes !in 1..1440 ||
                a.largestMissingRun !in 0..(a.expectedMinutes-a.coveredMinutes) ||
                !observed.isFinite() || observed < 0 || observed > a.coveredMinutes * plausiblePvMaxW / 60_000)
                return@mapNotNull null
            // Do not fill gaps with a guessed average. Report error as a sensitivity range for unknown energy.
            val possibleMissing = (a.expectedMinutes-a.coveredMinutes)*plausiblePvMaxW/60_000
            Comparison(r,observed,observed+possibleMissing,a.coveragePct)
        }
        val scores = matched.groupBy { it.row.leadDays to it.row.kind }.map { (key, v) ->
            ForecastScore(key.first,key.second,v.size,v.map { it.maeLow }.average(),v.map { it.maeHigh }.average(),
                v.map { it.biasLow }.average(),v.map { it.biasHigh }.average(),v.minOf { it.coverage },
                v.count { it.rangeHit == 1 },v.count { it.rangeHit == 0 },v.count { it.rangeHit == 2 })
        }.sortedWith(compareBy<ForecastScore> { it.kind.ordinal }.thenBy { it.leadDays })
        return ForecastAccuracySummary(rows.size,ended.size,ended.size-matched.size,scores)
    }
}
