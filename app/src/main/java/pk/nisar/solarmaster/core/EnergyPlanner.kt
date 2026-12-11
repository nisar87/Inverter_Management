package pk.nisar.solarmaster.core

/** What is known about the grid-only load (the pump) right now. Only CLEAR may support proposing grid disconnection. */
enum class PumpEvidence { UNKNOWN, NOT_CONFIRMED, STALE, PUMP_ACTIVE, PUMP_RECENT, CLEAR, TRAINING_MISSING, TRAINING_EXPIRED, AMBIGUOUS, CONFLICT }

/** Whether the learned pump on/off levels exist and are recent enough to rely on. */
enum class TrainingState { VALID, MISSING, EXPIRED }

/**
 * Conservative pump-protection evidence. The pump is a grid-only load: cutting the grid under it risks equipment, so
 * disconnection needs positive evidence, not the absence of evidence. Every doubtful input fails to CLEAR, and a small
 * residual is never enough on its own: a pump of any size looks small until its learned signature says otherwise.
 * Inferred absence of a pump is still only inference; live safety needs supervised validation.
 */
object PumpProtection {
    const val MAX_EVIDENCE_AGE_SEC = 120L
    const val RECENT_EPISODE_MIN = 10
    const val MAX_TOLERANCE_W = 400.0
    /** Smallest grid-only load treated as possibly a pump regardless of learning (the learner itself needs a 300 W step). */
    const val SMALL_PUMP_W = 300.0
    const val MAX_TRAINING_AGE_DAYS = 90

    /**
     * @param externalW estimated grid-only load (whole-house demand minus the inverter's AC input), null if unknown
     * @param toleranceW the stated error of that estimate; an estimate without a tolerance is not evidence
     * @param installationConfirmed the owner confirmed both devices measure the same installation
     * @param minutesSinceEpisode minutes since a pump-like episode of ANY length ended (or is still running), null if none recorded
     * @param training whether a valid, recent learned on/off signature exists
     * @param pumpPattern the learned comparison: true = looks like the pump running, false = matches the learned pump-off level, null = neither
     */
    fun evaluate(externalW: Double?, toleranceW: Double?, evidenceAgeSec: Long?, installationConfirmed: Boolean,
                 minutesSinceEpisode: Int?, training: TrainingState = TrainingState.MISSING, pumpPattern: Boolean? = null): PumpEvidence {
        if (!installationConfirmed) return PumpEvidence.NOT_CONFIRMED
        if (externalW == null || !externalW.isFinite() || externalW < 0 || toleranceW == null || !toleranceW.isFinite() ||
            toleranceW < 0 || toleranceW > MAX_TOLERANCE_W) return PumpEvidence.UNKNOWN
        if (evidenceAgeSec == null || evidenceAgeSec !in 0..MAX_EVIDENCE_AGE_SEC) return PumpEvidence.STALE
        val high = externalW + toleranceW >= SMALL_PUMP_W
        if (high) return if (pumpPattern == false) PumpEvidence.CONFLICT else PumpEvidence.PUMP_ACTIVE   // a load is present, whatever it is
        if (pumpPattern == true) return PumpEvidence.CONFLICT                                              // "pump" pattern with almost no load
        if (minutesSinceEpisode != null && minutesSinceEpisode < RECENT_EPISODE_MIN) return PumpEvidence.PUMP_RECENT
        if (training == TrainingState.MISSING) return PumpEvidence.TRAINING_MISSING
        if (training == TrainingState.EXPIRED) return PumpEvidence.TRAINING_EXPIRED
        if (pumpPattern == null) return PumpEvidence.AMBIGUOUS
        return PumpEvidence.CLEAR
    }

    fun trainingState(trained: Boolean, trainedAtMs: Long?, nowMs: Long): TrainingState = when {
        !trained || trainedAtMs == null -> TrainingState.MISSING
        nowMs - trainedAtMs !in 0..MAX_TRAINING_AGE_DAYS * 86_400_000L -> TrainingState.EXPIRED
        else -> TrainingState.VALID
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
