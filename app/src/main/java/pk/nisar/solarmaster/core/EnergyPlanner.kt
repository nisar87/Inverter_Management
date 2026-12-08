package pk.nisar.solarmaster.core

/** What is known about the grid-only load (the pump) right now. Only CLEAR may support proposing grid disconnection. */
enum class PumpEvidence { UNKNOWN, NOT_CONFIRMED, STALE, PUMP_ACTIVE, PUMP_RECENT, CLEAR }

/**
 * Conservative pump-protection evidence. The pump is a grid-only load: cutting the grid under it risks equipment, so
 * disconnection needs positive evidence, not the absence of evidence. Every doubtful input fails to CLEAR.
 */
object PumpProtection {
    const val MAX_EVIDENCE_AGE_SEC = 120L
    const val RECENT_EPISODE_MIN = 10
    const val MAX_TOLERANCE_W = 400.0

    /**
     * @param externalW estimated grid-only load (whole-house demand minus the inverter's AC input), null if unknown
     * @param toleranceW the stated error of that estimate; an estimate without a tolerance is not evidence
     * @param installationConfirmed the owner confirmed both devices measure the same installation
     * @param minutesSinceEpisode minutes since a pump-like demand episode ended, null if none recorded
     */
    fun evaluate(externalW: Double?, toleranceW: Double?, evidenceAgeSec: Long?, installationConfirmed: Boolean,
                 minutesSinceEpisode: Int?, heavyW: Double = Policy().heavyExternalW): PumpEvidence {
        if (!installationConfirmed) return PumpEvidence.NOT_CONFIRMED
        if (externalW == null || !externalW.isFinite() || externalW < 0 || toleranceW == null || !toleranceW.isFinite() ||
            toleranceW < 0 || toleranceW > MAX_TOLERANCE_W) return PumpEvidence.UNKNOWN
        if (evidenceAgeSec == null || evidenceAgeSec !in 0..MAX_EVIDENCE_AGE_SEC) return PumpEvidence.STALE
        if (externalW + toleranceW >= heavyW) return PumpEvidence.PUMP_ACTIVE
        if (minutesSinceEpisode != null && minutesSinceEpisode < RECENT_EPISODE_MIN) return PumpEvidence.PUMP_RECENT
        return PumpEvidence.CLEAR
    }
}

/** Why the battery is, or is not, being drawn down. Used for explanation and for waiting out passing clouds. */
enum class Shortfall { NONE, PASSING_CLOUD, CURTAILED, INSUFFICIENT_SOLAR, EXCESSIVE_LOAD, UNKNOWN }

object ShortfallClassifier {
    /**
     * @param dischargeW measured battery discharge power (current x voltage), null if not measured
     * @param recentPeakSolarW highest solar reading in the last 15 minutes, null if unknown
     * @param dischargeSustainedMin minutes the discharge has held
     */
    fun classify(solarW: Double?, loadW: Double?, dischargeW: Double?, recentPeakSolarW: Double?,
                 dischargeSustainedMin: Int, p: Policy = Policy()): Shortfall {
        if (solarW == null || loadW == null || !solarW.isFinite() || !loadW.isFinite()) return Shortfall.UNKNOWN
        val draining = dischargeW != null && dischargeW.isFinite() && dischargeW >= p.minDischargeW
        if (dischargeW == null) return if (solarW >= loadW) Shortfall.NONE else Shortfall.UNKNOWN
        val peak = recentPeakSolarW?.takeIf { it.isFinite() && it >= solarW } ?: solarW
        val dropped = peak > 0 && solarW < 0.5 * peak            // far below what the array just produced
        if (!draining) return if (dropped && solarW >= loadW - p.minDischargeW) Shortfall.CURTAILED else Shortfall.NONE
        if (dropped && dischargeSustainedMin < p.deficitSustainedMin) return Shortfall.PASSING_CLOUD
        // Sustained drawdown: low solar is the cause; healthy solar that still cannot carry the house means too much load.
        return if (solarW <= p.solarOnW || dropped) Shortfall.INSUFFICIENT_SOLAR else Shortfall.EXCESSIVE_LOAD
    }
}

data class ReserveRequirement(val pct: Double, val reasons: List<String>)

/** Dynamic reserve: the owner's base level, raised to cover the coming night and a weak forecast, never lowered. */
object DynamicReserve {
    const val FLOOR_PCT = 30.0              // charge the flooded bank should not be taken below overnight
    const val MAX_PCT = 90.0
    const val UNKNOWN_INPUT_MARGIN = 10.0
    const val WEAK_FORECAST_MARGIN = 8.0
    const val STRESSED_BATTERY_MARGIN = 5.0
    const val LOOKAHEAD_MIN = 240

    /**
     * @param minutesToSunset negative after sunset
     * @param minutesToSunrise minutes until the next sunrise
     * @param expectedNightLoadW typical house demand overnight
     * @param forecastTomorrowKwh calibrated or reference production forecast for tomorrow, null if none
     * @param typicalDayKwh the site's usual production for comparison, null if unknown
     * @param lowVoltageMinutes recent minutes under the battery warning voltage (battery condition)
     */
    fun required(basePct: Double, minutesToSunset: Int?, minutesToSunrise: Int?, expectedNightLoadW: Double?, bankWh: Double,
                 forecastTomorrowKwh: Double?, typicalDayKwh: Double?, lowVoltageMinutes: Int): ReserveRequirement {
        val reasons = mutableListOf("BASE")
        var pct = basePct
        val timeKnown = minutesToSunset != null && minutesToSunrise != null && minutesToSunrise > 0
        val loadKnown = expectedNightLoadW != null && expectedNightLoadW.isFinite() && expectedNightLoadW >= 0 && bankWh.isFinite() && bankWh > 0
        if (!timeKnown || !loadKnown) {
            pct += UNKNOWN_INPUT_MARGIN; reasons += "INPUTS_UNKNOWN"
        } else if (minutesToSunset!! <= LOOKAHEAD_MIN) {
            val darkHours = minutesToSunrise!! / 60.0
            val needPct = expectedNightLoadW!! * darkHours / bankWh * 100.0
            val need = FLOOR_PCT + needPct
            if (need > pct) { pct = need; reasons += "NIGHT_DEMAND" }
        }
        if (forecastTomorrowKwh != null && typicalDayKwh != null && typicalDayKwh > 0 && forecastTomorrowKwh < 0.5 * typicalDayKwh) {
            pct += WEAK_FORECAST_MARGIN; reasons += "WEAK_FORECAST"
        } else if (forecastTomorrowKwh == null && minutesToSunset != null && minutesToSunset <= LOOKAHEAD_MIN) {
            reasons += "FORECAST_UNKNOWN"           // no extra margin: the base and night demand already cover a no-sun day
        }
        if (lowVoltageMinutes > 0) { pct += STRESSED_BATTERY_MARGIN; reasons += "BATTERY_STRESSED" }
        return ReserveRequirement(pct.coerceIn(basePct, maxOf(basePct, MAX_PCT)), reasons)
    }
}
