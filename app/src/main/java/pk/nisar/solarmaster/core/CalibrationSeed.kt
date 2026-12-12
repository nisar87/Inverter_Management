package pk.nisar.solarmaster.core

import java.time.LocalDate

/** One past day: what was forecast and what the meter later measured (kWh). */
data class SeedDay(val date: LocalDate, val forecastKwh: Double, val actualKwh: Double)

/** Per-month correction factors seeded from past (forecast, actual) pairs or a user/server-supplied table.
 * Pure and non-secret. Thin data is shrunk toward 1.0; results are always within [MIN_FACTOR, MAX_FACTOR]. */
object CalibrationSeed {
    const val MIN_FACTOR = 0.5
    const val MAX_FACTOR = 1.5
    /** Shrinkage strength: with n days the raw ratio keeps weight n / (n + SHRINK_DAYS). */
    const val SHRINK_DAYS = 10.0
    const val MIN_FORECAST_KWH = 0.5

    private fun clamp(v: Double) = v.coerceIn(MIN_FACTOR, MAX_FACTOR)

    /** month (1..12) -> factor. Months without any valid day are omitted. Ratio of sums, so big days weigh more. */
    fun monthlyFactors(days: List<SeedDay>): Map<Int, Double> =
        days.distinctBy { it.date }
            .filter { it.forecastKwh.isFinite() && it.actualKwh.isFinite() && it.forecastKwh >= MIN_FORECAST_KWH &&
                it.actualKwh >= 0 && it.actualKwh <= it.forecastKwh * 5 }
            .groupBy { it.date.monthValue }
            .mapValues { (_, rows) ->
                val ratio = rows.sumOf { it.actualKwh } / rows.sumOf { it.forecastKwh }
                val w = rows.size / (rows.size + SHRINK_DAYS)
                clamp(1.0 + (ratio - 1.0) * w)
            }

    /** Parses "1=0.9,2=0.95,..." (also ':' and ';' or whitespace separators). Invalid or out-of-bounds entries are dropped,
     * never clamped, so a corrupt value cannot silently become a plausible one. */
    fun parseTable(text: String): Map<Int, Double> {
        if (text.isBlank() || text.length > 2_000) return emptyMap()
        val out = HashMap<Int, Double>()
        for (part in text.split(',', ';', '\n')) {
            val kv = part.trim().split('=', ':').map { it.trim() }
            if (kv.size != 2) continue
            val m = kv[0].toIntOrNull() ?: continue
            val f = kv[1].toDoubleOrNull() ?: continue
            if (m in 1..12 && f.isFinite() && f in MIN_FACTOR..MAX_FACTOR) out[m] = f
        }
        return out
    }

    fun formatTable(table: Map<Int, Double>): String =
        table.toSortedMap().entries.joinToString(",") { "${it.key}=${"%.3f".format(java.util.Locale.ROOT, it.value)}" }
}

/** Prefer the calibrated forecast only when it has demonstrably beaten the uncalibrated reference on past days. */
object ForecastChoice {
    const val MIN_SCORED_DAYS = 5

    private fun meanError(scores: List<ForecastScore>): Pair<Int, Double>? {
        val n = scores.sumOf { it.count }
        if (n <= 0) return null
        val e = scores.sumOf { (it.maeLowKwh + it.maeHighKwh) / 2 * it.count } / n
        return if (e.isFinite()) n to e else null
    }

    /** True only if both kinds have at least [minDays] scored days and calibrated mean error is strictly lower. */
    fun calibratedBeatsReference(summary: ForecastAccuracySummary?, minDays: Int = MIN_SCORED_DAYS): Boolean {
        if (summary == null) return false
        val cal = meanError(summary.scores.filter { it.kind == ForecastKind.CALIBRATED }) ?: return false
        val ref = meanError(summary.scores.filter { it.kind == ForecastKind.REFERENCE }) ?: return false
        return cal.first >= minDays && ref.first >= minDays && cal.second < ref.second
    }

    /** Calibrated kWh when it has earned preference, else the uncalibrated reference; falls back to whichever exists. */
    fun chooseKwh(calibratedKwh: Double?, referenceKwh: Double?, summary: ForecastAccuracySummary?): Double? {
        val cal = calibratedKwh?.takeIf { it.isFinite() }
        val ref = referenceKwh?.takeIf { it.isFinite() }
        return if (cal != null && calibratedBeatsReference(summary)) cal else ref ?: cal
    }
}
