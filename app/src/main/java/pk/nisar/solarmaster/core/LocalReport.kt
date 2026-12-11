package pk.nisar.solarmaster.core

import java.util.Locale

/**
 * AUD-11 / I01 fallback: a plain summary of a completed period, from exactly the evidence the optional AI would receive, made on the
 * phone with no network call and no cost. It states numbers; it does not advise, and it never changes a setting.
 */
object LocalReport {
    private fun n(v: Any?) = (v as? Number)?.toDouble()
    private fun f(v: Double) = String.format(Locale.ENGLISH, "%.1f", v)

    fun summary(r: ReportRequest, evidence: Map<String, Any>?): String? {
        if (evidence == null) return null
        val lines = ArrayList<String>()
        n(evidence["pvKwh"])?.let { lines += "Solar produced ${f(it)} kWh." }
        n(evidence["inverterLoadKwh"])?.let { lines += "The inverter supplied ${f(it)} kWh to the house." }
        n(evidence["inverterGridKwh"])?.let { lines += "It took ${f(it)} kWh from the grid." }
        n(evidence["wholeHouseImportKwh"])?.let { lines += "The meter counted ${f(it)} kWh of grid import for the whole house." }
        n(evidence["peakDemandW"])?.let { lines += "Peak demand was ${it.toInt()} W." }
        n(evidence["meterRemainingKwh"])?.let { lines += "The active meter has ${f(it)} kWh left in its plan." }
        n(evidence["dataCoveragePct"])?.let { if (it < 100) lines += "Based on ${it.toInt()} % of the period's days." }
        if (lines.isEmpty()) return null
        return r.kind.replaceFirstChar { it.uppercase() } + " " + r.period + ": " + lines.joinToString(" ")
    }
}
