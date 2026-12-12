package pk.nisar.solarmaster.core

/**
 * Estimated open-circuit voltage (Voc) of a series string on a cold morning, before the inverter loads it. The working voltage the inverter
 * reports is lower and does not show this risk (audit H-2). Estimate only: the real figures are on the panel label; an installer must confirm.
 */
object PvStringEstimate {
    /** Voc of [panels] in series at [tempC]; [vocAt25] is one panel's label figure, [coeffPctPerC] its Voc temperature coefficient (negative). Null when unknown. */
    fun vocAt(panels: Int, vocAt25: Double, coeffPctPerC: Double, tempC: Double): Double? {
        if (panels !in 1..40 || !vocAt25.isFinite() || vocAt25 !in 10.0..100.0 || !coeffPctPerC.isFinite() || coeffPctPerC !in -1.0..0.0 || !tempC.isFinite()) return null
        return panels * vocAt25 * (1.0 + coeffPctPerC / 100.0 * (tempC - 25.0))
    }
    enum class Level { UNKNOWN, OK, CLOSE, OVER }
    fun level(voc: Double?, limitV: Double, closeMarginV: Double = 20.0): Level = when {
        voc == null -> Level.UNKNOWN
        voc >= limitV -> Level.OVER
        voc >= limitV - closeMarginV -> Level.CLOSE
        else -> Level.OK
    }
}
