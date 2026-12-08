package pk.nisar.solarmaster.core

/** One decoded reading from the whole-house Tuya breaker. A value the device did not send is null, never zero. */
data class BreakerReading(
    val importKwh: Double?, val importRaw: Long?, val faultBits: Long?, val prepaidOn: Boolean?, val prepaidKwh: Double?,
    val leakMa: Double?, val closed: Boolean?, val powerFactor: Double?, val hz: Double?, val volts: Double?, val amps: Double?, val watts: Double?
) {
    /** Active power should be about volts x amps x power factor. A large mismatch means a partial or mixed reading. */
    fun powerConsistent(tolerance: Double = 0.1): Boolean? {
        val v = volts ?: return null; val a = amps ?: return null; val pf = powerFactor ?: return null; val w = watts ?: return null
        val calc = v * a * pf
        return Math.abs(calc - w) <= maxOf(tolerance * maxOf(calc, w), 20.0)
    }
}

/**
 * Breaker data points (observed on the owner's unit, protocol 3.4). The position is DPS 16. DPS 1 is the energy counter
 * and DPS 19 is ignored; a generic scanner labelled the unit "Off" while DPS 16 was true.
 */
object TuyaDecode {
    private fun long(m: Map<String, Any?>, k: String): Long? = when (val v = m[k]) {
        is Byte, is Short, is Int, is Long -> (v as Number).toLong()
        is Float, is Double -> (v as Number).toDouble().takeIf { it.isFinite() && it >= 0 && it < Long.MAX_VALUE.toDouble() && it % 1.0 == 0.0 }?.toLong()
        is String -> v.toLongOrNull()
        else -> null
    }?.takeIf { it >= 0 }
    private fun bool(m: Map<String, Any?>, k: String): Boolean? = m[k] as? Boolean

    fun decode(dps: Map<String, Any?>): BreakerReading {
        val raw = long(dps, "1")
        fun scaled(k: String, div: Double) = long(dps, k)?.let { it / div }
        return BreakerReading(
            importKwh = raw?.let { it / 100.0 }, importRaw = raw, faultBits = long(dps, "9"), prepaidOn = bool(dps, "11"),
            prepaidKwh = scaled("13", 10.0), leakMa = long(dps, "15")?.toDouble(), closed = bool(dps, "16"),
            powerFactor = scaled("104", 1000.0), hz = scaled("105", 10.0), volts = scaled("116", 10.0),
            amps = scaled("117", 1000.0), watts = long(dps, "118")?.toDouble()
        )
    }

    /** Merges a partial update into the last full reading's data points. Newer values win; missing ones are kept. */
    fun merge(old: Map<String, Any?>, update: Map<String, Any?>): Map<String, Any?> = old + update

    enum class Freshness { FRESH, UNCHANGED, STALE, UNKNOWN }

    /**
     * A successful socket call is not proof of fresh data. After a refresh request, the reading counts as fresh only if the
     * answer arrived in time and something measurable moved (the counter, the power or the current). Identical values can be
     * legitimate, so they are reported as UNCHANGED rather than as an error.
     */
    fun freshness(prev: BreakerReading?, now: BreakerReading, refreshAnswered: Boolean, ageMs: Long, maxAgeMs: Long = 120_000): Freshness {
        if (ageMs !in 0..maxAgeMs) return Freshness.STALE
        if (!refreshAnswered) return if (prev == null) Freshness.UNKNOWN else Freshness.STALE
        if (now.importRaw == null && now.closed == null && now.watts == null) return Freshness.UNKNOWN
        if (prev == null) return Freshness.FRESH
        val moved = prev.importRaw != now.importRaw || prev.watts != now.watts || prev.amps != now.amps || prev.volts != now.volts
        return if (moved) Freshness.FRESH else Freshness.UNCHANGED
    }

    /** Whole-house import between two counter values, in hundredths of kWh. Null for a reset, rollover or missing value. */
    fun deltaHundredths(prev: Long?, now: Long?): Long? {
        if (prev == null || now == null || now < prev) return null
        return now - prev
    }

    /**
     * Observation mode may send exactly one write: the sensor refresh (DPS 106 = true). Switching the breaker (16), protection,
     * prepayment and every other data point are refused.
     */
    fun observationWriteAllowed(dpsKey: String, value: Any?): Boolean = dpsKey == "106" && value == true
}
