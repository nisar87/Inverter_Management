package pk.nisar.solarmaster.data

data class Status(
    val acVolt: Double, val acFreq: Double, val acWatt: Double, val acAmp: Double,
    val outVolt: Double, val outFreq: Double,
    val pvVolt: Double, val pvWatt: Double, val pvAmp: Double, val pvEff: Double,
    val temp1: Double, val temp2: Double, val fan: Double,
    val loadW: Double, val loadVA: Double, val loadPct: Double, val loadA: Double,
    val battVolt: Double, val battPct: Double,
    val chgA: Double, val chgW: Double, val disA: Double, val disW: Double,
    val mode: String, val error: String, val chargeMode: String,
    val lastUpdate: String, val updateAgeMin: Long, val fetchedAt: Long,
    /** false when the provider sent no grid voltage at all: then the grid state is not guessed from a missing 0. */
    val acKnown: Boolean = true,
    /** Provider fields that were blank. Automatic actions are refused while any of these is missing. */
    val missing: List<String> = emptyList(),
    /** Valid numeric current received from the provider, distinct from a missing field. */
    val observedChargeA: Double? = null,
    val observedDischargeA: Double? = null,
    val observedBattV: Double? = null,
    val observedSoc: Double? = null,
    val observedPvW: Double? = null,
    val observedLoadW: Double? = null,
    val observedTempsC: List<Double> = emptyList(),
    val observedAcW: Double? = null,
    /** Null means these optional raw alert fields were not independently validated
     * (legacy/shared snapshots). Separate from automation-required missing fields. */
    val alertMissing: List<String>? = null
) {
    /** The WiFi module has not reported for 5 minutes or more: everything shown is old. */
    val stale: Boolean get() = updateAgeMin < 0 || updateAgeMin >= 5

    /** Follows the inverter's own grid limits and its "AC Input Range" setting (see GridDetector). */
    val gridOn: Boolean get() = if (!acKnown) (!Store.ready || Store.b("grid_on", true)) else pk.nisar.solarmaster.core.GridDetector.isOn(
        acVolt,
        if (Store.ready) Store.b("grid_on", true) else true,
        if (Store.ready) Store.b("ac_appliance", false) else false,
        pk.nisar.solarmaster.core.SystemProfile.current().grid
    )
    val maxTemp: Double get() = maxOf(temp1, temp2)
}

data class DayUsage(
    val date: String, val pv: Double, val pvBatt: Double, val gridBatt: Double,
    val battLoad: Double, val gridLoad: Double, val outLoad: Double,
    val peakPv: Double, val peakLoad: Double
) {
    /** Units drawn from the grid through the inverter (what the electricity meter sees, minus the pump). */
    val gridUnits: Double get() = gridLoad + gridBatt
}

data class Fault(val date: String, val start: String, val end: String, val text: String) {
    val key: String get() = "$date|$start|$text"
    val isGridFail: Boolean get() = text.contains("Grid Line Fail", true)
}

data class Setting(val key: String, val label: String, val value: String, val options: List<String>, val generation: String = "")

data class ChartPoint(val time: String, val loadW: Float, val pvW: Float, val battV: Float, val acVolt: Float)

data class AlertEntry(val time: Long, val rule: String, val title: String, val text: String)
