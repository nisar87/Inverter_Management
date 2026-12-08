package pk.nisar.solarmaster.core

import pk.nisar.solarmaster.data.DayUsage
import pk.nisar.solarmaster.data.Fault
import pk.nisar.solarmaster.data.Setting

data class Advice(val title: String, val text: String, val key: String? = null, val value: String? = null)

/**
 * Looks at the current inverter settings together with this month's faults and usage and
 * suggests changes. Suggestions only; nothing is changed without the user's confirmation.
 */
object Advisor {
    private fun List<Setting>.v(k: String) = firstOrNull { it.key == k }?.value ?: ""
    private fun List<Setting>.opt(k: String, want: Double): String? =
        firstOrNull { it.key == k }?.options?.firstOrNull { it.toDoubleOrNull() == want }

    fun advise(settings: List<Setting>, faults: List<Fault>, days: List<DayUsage>, capacityW: Float): List<Advice> {
        if (settings.isEmpty()) return emptyList()
        val out = ArrayList<Advice>()
        val battLow = faults.count { it.text.contains("Battery Low", true) }
        val peak = days.takeLast(30).maxOfOrNull { it.peakLoad } ?: 0.0

        val cut = settings.v("battery_cut-off_volt").toDoubleOrNull()
        if (cut != null && cut < 22.0) out += Advice(
            "Battery cut-off is very low ($cut V)",
            "$cut V on a 24 V lead-acid bank means the batteries are completely empty before the inverter stops. " +
                "Deep discharge like this shortens the life of tubular batteries. 22.0 V or higher is kinder to them.",
            "battery_cut-off_volt", settings.opt("battery_cut-off_volt", 22.0))

        val btg = settings.v("back_to_grid_volt").toDoubleOrNull()
        if (battLow > 0 && btg != null && btg < 24.5) out += Advice(
            "Battery Low error happened $battLow time(s) this month",
            "The battery is being drained to the error level. Raising \"Back To Grid Volt\" from $btg V makes the inverter " +
                "return to grid earlier (when grid is available) instead of running the battery flat.",
            "back_to_grid_volt", settings.opt("back_to_grid_volt", 24.5))

        if (settings.v("overload_restart").equals("Disable", true)) out += Advice(
            "Overload restart is off",
            "After an overload fault the inverter stays stopped until someone resets it. With this on it tries to restart by itself.",
            "overload_restart", "Enable")

        if (settings.v("over_temperature_restart").equals("Disable", true)) out += Advice(
            "Over-temperature restart is off",
            "After an over-temperature fault the inverter stays stopped. With this on it restarts by itself once it has cooled down.",
            "over_temperature_restart", "Enable")

        if (settings.v("overload_bypass").equals("Disable", true)) out += Advice(
            "Overload bypass is off" + if (peak >= capacityW * 0.95) " (peak load reached ${peak.toInt()} W)" else "",
            "With Overload Bypass on, the inverter hands the load directly to the grid during an overload in battery mode " +
                "(when grid is available) instead of shutting down. It costs nothing and is worth having on; capacity is ${capacityW.toInt()} W.",
            "overload_bypass", "Enable")

        val acChg = settings.v("ac_charging_current").toDoubleOrNull()
        if (acChg != null && acChg <= 10 && battLow > 0) out += Advice(
            "Grid charging current is low (${acChg.toInt()} A)",
            "With grid available only a few hours a day, ${acChg.toInt()} A may not refill a 210 Ah bank. 20 A (about one tenth of the capacity) " +
                "charges faster, but it will use more grid units, which works against your unit limit. Change only if battery backup matters more.",
            "ac_charging_current", settings.opt("ac_charging_current", 20.0))

        if (settings.v("battery_equalization").equals("Disable", true)) out += Advice(
            "Battery equalization is off",
            "Flooded tubular batteries usually benefit from an equalization charge about once a month (it mixes the acid and balances the cells). " +
                "Check the battery maker's advice and the water level before enabling.",
            "battery_equalization", "Enable")

        if (out.isEmpty()) out += Advice("Settings look reasonable", "Nothing stands out in the current settings and this month's fault history.")
        return out
    }
}
