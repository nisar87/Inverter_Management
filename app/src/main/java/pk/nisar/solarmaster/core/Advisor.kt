package pk.nisar.solarmaster.core

import pk.nisar.solarmaster.data.Fault
import pk.nisar.solarmaster.data.Setting
import kotlin.math.abs

/**
 * One piece of advice for one inverter setting.
 * [oneTap] is false for anything that touches charging voltages or the battery type: those are shown as information only.
 * [rank] orders the cards: battery health first.
 */
data class Advice(
    val key: String, val title: String, val current: String, val advised: String?,
    val reason: String, val data: String, val cost: String, val oneTap: Boolean, val rank: Int, val info: Boolean = false
)

/** What the advisor knows besides the inverter's settings. */
data class AdviceInput(
    val settings: List<Setting>, val profile: SystemProfile,
    val stats: List<DayStat>,            // newest first; today may be included, it is ignored
    val faults: List<Fault>,             // fault log with dates
    val today: String,
    /** The meter in use is on course to pass its limit before the next reading. Null when not known. */
    val meterOverLimit: Boolean? = null,
    val windowDays: Int = 15
)

/**
 * The single set of rules for settings advice. The tuner uses the same rules (see Tuner), so there is one place to change them.
 * Everything comes from the system profile and stored data; nothing is fixed for one battery or one inverter.
 */
object Advisor {
    private fun List<Setting>.get(k: String) = firstOrNull { it.key == k }
    private fun String.norm() = lowercase().replace(Regex("[^a-z0-9]+"), " ").trim()
    private fun fmtV(v: Double) = String.format(java.util.Locale.US, "%.1f", v)

    private fun Setting.optNum(want: Double, up: Boolean? = null): String? {
        val nums = options.mapNotNull { o -> o.filter { it.isDigit() || it == '.' }.toDoubleOrNull()?.let { o to it } }
        return when (up) {
            null -> nums.minByOrNull { abs(it.second - want) }?.first
            true -> nums.filter { it.second >= want - 1e-9 }.minByOrNull { it.second }?.first
            false -> nums.filter { it.second <= want + 1e-9 }.maxByOrNull { it.second }?.first
        }
    }

    private fun Setting.optText(vararg words: String): String? =
        options.firstOrNull { o -> val n = o.norm(); words.all { n.contains(it) } }

    private fun num(v: String?) = v?.filter { it.isDigit() || it == '.' }?.toDoubleOrNull()

    /** Cut-off voltage that matches the reserve to keep, for a lead-acid bank (23.0 V for 45% on 24 V; scaled by bank voltage). */
    fun cutoffTarget(p: SystemProfile): Double {
        val per24 = when {
            p.reservePct >= 50 -> 23.5
            p.reservePct >= 40 -> 23.0
            p.reservePct >= 30 -> 22.5
            else -> 22.0
        }
        return per24 * p.bankV / 24.0
    }

    /** Days of the window that have data, and how many of them the battery reached full. */
    fun fullDays(stats: List<DayStat>, today: String, window: Int): Pair<Int, Int> {
        val d = DayStats.lastDays(stats, today, window).filter { it.samples >= 20 }
        return d.count { it.reachedFull } to d.size
    }

    fun advise(inp: AdviceInput): List<Advice> {
        val st = inp.settings
        if (st.isEmpty()) return emptyList()
        val p = inp.profile
        val out = ArrayList<Advice>()
        val (full, have) = fullDays(inp.stats, inp.today, inp.windowDays)
        val notFull = have - full
        val enough = have >= 5
        val fullText = if (have == 0) "Not enough stored days yet." else "The battery reached full on $full of the last $have days."
        val window = DayStats.lastDays(inp.stats, inp.today, inp.windowDays)
        val lowEvents = inp.faults.count { FaultLog.isBatteryLow(it) && FaultDate.inRange(it, java.time.LocalDate.parse(inp.today).minusDays(inp.windowDays.toLong()), java.time.LocalDate.MAX) }
        val lead = !p.battType.contains("lithium", true)

        // 1. Battery cut-off voltage
        st.get("battery_cut-off_volt")?.let { s ->
            val cur = num(s.value)
            if (cur != null && lead) {
                val floor = 22.0 * p.bankV / 24.0
                val target = cutoffTarget(p).coerceIn(maxOf(p.cutoffMinV, floor), p.cutoffMaxV)
                val adv = s.optNum(target, null)
                if (adv != null && cur < target - 0.2 && num(adv) != cur) out += Advice(
                    s.key, "Battery cut-off", "${fmtV(cur)} V", adv,
                    "${fmtV(p.cutoffMinV)} V is the lowest the inverter allows and means a fully flat battery. Stopping at $adv V keeps about ${p.reservePct.toInt()}% in the battery and protects ${p.battType.lowercase()} batteries. It also shortens backup in a long outage.",
                    if (lowEvents > 0) "Battery low happened $lowEvents time(s) in the last ${inp.windowDays} days." else "A full discharge shortens battery life.",
                    "Cost: less backup in a long outage.", true, 1)
            }
        }

        // 2. Maximum charging current
        st.get("max_charging_current")?.let { s ->
            val cur = num(s.value)
            val lo = p.capAh * 0.10
            val hi = p.chargeCeilingA
            if (cur != null) {
                if (cur > hi + 0.01) s.optNum(hi, false)?.let { adv -> if (num(adv) != cur) out += Advice(s.key, "Maximum charging current", "${cur.toInt()} A", adv,
                    "Too much current heats the battery. The limit for this bank is ${hi.toInt()} A.", "Capacity ${p.capAh.toInt()} Ah" + if (p.makerMaxChgA > 0) ", maker's limit ${p.makerMaxChgA.toInt()} A." else ", 20% of capacity.",
                    "Cost: slower charging on strong sun.", true, 2) }
                else if (cur < lo - 0.01) s.optNum(lo, true)?.let { adv -> if (num(adv) != cur) out += Advice(s.key, "Maximum charging current", "${cur.toInt()} A", adv,
                    "Too little current never fills the bank. It should be at least ${lo.toInt()} A for ${p.capAh.toInt()} Ah.", fullText,
                    "Cost: more heat while charging.", true, 2) }
            }
        }

        // 3. Grid charging current
        st.get("ac_charging_current")?.let { s ->
            val cur = num(s.value)
            if (cur != null) {
                val target = p.chargeTargetA
                val tOpt = s.optNum(target, false)
                val tNum = num(tOpt)
                if (tOpt != null && tNum != null) {
                    when {
                        cur > p.chargeCeilingA + 0.01 -> out += Advice(s.key, "Grid charging current", "${cur.toInt()} A", tOpt,
                            "Charging faster than ${p.chargeCeilingA.toInt()} A heats the battery.", fullText, "Cost: slower charging from the grid.", true, 3)
                        cur < tNum && ((enough && notFull >= 3) || lowEvents > 0) -> out += Advice(s.key, "Grid charging current", "${cur.toInt()} A", tOpt,
                            "A battery that stays partly charged for days wears out faster. ${tNum.toInt()} A is about one tenth of its capacity.",
                            fullText + if (lowEvents > 0) " Battery low happened $lowEvents time(s)." else "", "Cost: uses grid units sooner.", true, 3)
                        cur > tNum && inp.meterOverLimit == true && enough && notFull == 0 -> {
                            val lower = s.optNum(cur - 1e-6, false)?.takeIf { num(it) != cur } ?: s.options.mapNotNull { o -> num(o)?.let { o to it } }.filter { it.second < cur }.maxByOrNull { it.second }?.first
                            if (lower != null) out += Advice(s.key, "Grid charging current", "${cur.toInt()} A", lower,
                                "The meter in use is on course to pass its limit and the battery reaches full every day.", fullText,
                                "Cost: the battery fills a little slower after an outage.", true, 3)
                        }
                    }
                }
            }
        }

        // 4. Output source priority
        st.get("output_source_priority")?.let { s ->
            val sbu = s.value.norm().contains("sbu")
            val solar = s.value.norm().let { it == "solar" || it.startsWith("solar") && !it.contains("sbu") }
            if (p.goal == "health" && sbu) s.optText("solar")?.takeIf { !it.norm().contains("sbu") }?.let { adv ->
                out += Advice(s.key, "Output source priority", s.value, adv,
                    "SBU saves grid units by cycling the battery every night. With battery health first, \"$adv\" uses the battery only when grid and solar are not enough.",
                    "Your goal is battery health first.", "Cost: more grid units.", true, 5)
            } else if (p.goal == "units" && solar) s.optText("sbu")?.let { adv ->
                out += Advice(s.key, "Output source priority", s.value, adv,
                    "SBU runs the home from solar, then battery, and uses the grid last. That saves grid units.",
                    "Your goal is fewest grid units.", "Cost: the battery is cycled every night.", true, 5)
            }
        }

        // 5. Charger source priority
        st.get("charger_source_priority")?.let { s ->
            val v = s.value.norm()
            val solarFirst = v.contains("solar") && v.contains("first")
            if (solarFirst && enough && notFull >= 3) s.optText("solar", "utility")?.takeIf { it.norm() != v }?.let { adv ->
                out += Advice(s.key, "Charger source priority", s.value, adv,
                    "The battery did not reach full on $notFull of $have days, so the grid should help charge it.", fullText,
                    "Cost: uses grid units.", true, 4)
            } else if (!solarFirst && v.contains("utility")) s.optText("solar", "first")?.let { adv ->
                if (!(enough && notFull >= 3)) out += Advice(s.key, "Charger source priority", s.value, adv,
                    "Grid charges only when solar cannot.", fullText, "Cost: none.", true, 4)
            }
        }

        // 6. Back To Grid voltage
        st.get("back_to_grid_volt")?.let { s ->
            val cur = num(s.value)
            val cut = num(st.get("battery_cut-off_volt")?.value)
            if (cur != null && cut != null && cur < cut + 1.0 - 1e-9) s.optNum(cut + 1.0, true)?.let { adv ->
                if (num(adv) != cur) out += Advice(s.key, "Back To Grid voltage", "${fmtV(cur)} V", adv,
                    "It should be at least 1.0 V above the cut-off ($cut V). It only matters while the grid is available. It does not prevent a low battery in an outage.",
                    "Cut-off is ${fmtV(cut)} V.", "Cost: the load returns to the grid a little earlier.", true, 7)
            }
        }

        // 7. Restart and bypass
        listOf(
            Triple("overload_restart", "Restart after overload", "After an overload fault the inverter stays stopped until someone resets it. With this on it restarts by itself."),
            Triple("over_temperature_restart", "Restart after over-temperature", "After an over-temperature fault the inverter stays stopped. With this on it restarts by itself once it cools down."),
            Triple("overload_bypass", "Overload bypass", "On an overload in battery mode the inverter passes the load to the grid, if it is available, instead of shutting down.")
        ).forEach { (k, title, why) ->
            val s = st.get(k) ?: return@forEach
            if (s.value.equals("Disable", true)) (s.options.firstOrNull { it.equals("Enable", true) })?.let { en ->
                val peak = window.maxOfOrNull { it.maxLoad } ?: 0.0
                out += Advice(k, title, "Off", en, why,
                    if (k == "overload_bypass" && peak > 0) "Highest load in the last ${inp.windowDays} days: ${peak.toInt()} W of ${p.ratedW.toInt()} W." else "Confirmed by the inverter manual.",
                    "Cost: none.", true, 8)
            }
        }

        // 8. Battery equalization (flooded types only)
        st.get("battery_equalization")?.let { s ->
            if (p.isFlooded && s.value.equals("Disable", true)) s.options.firstOrNull { it.equals("Enable", true) }?.let { en ->
                out += Advice(s.key, "Battery equalization", "Off", en,
                    "Flooded batteries benefit from an equalization charge about once a month. It mixes the acid and balances the cells. Check the water level first.",
                    if (p.makerEqual > 0) "Maker's equalization voltage: ${fmtV(p.makerEqual)} V." else "Maker's equalization voltage is not entered, so no voltage is advised.",
                    "Cost: a longer charge once a month.", true, 6)
            }
        }

        // 9. Bulk and float voltage: compare only with the maker's figures
        listOf(Triple("bulk_charging_volt", "Bulk charging voltage", p.makerBulk), Triple("float_charging_volt", "Float charging voltage", p.makerFloat)).forEach { (k, title, maker) ->
            val s = st.get(k) ?: return@forEach
            val cur = num(s.value)
            if (maker > 0 && cur != null) { if (abs(cur - maker) > 0.15) out += Advice(k, title, "${fmtV(cur)} V", null,
                "The battery maker gives ${fmtV(maker)} V. A wrong charging voltage damages a battery slowly.", "Inverter: ${fmtV(cur)} V. Maker: ${fmtV(maker)} V.",
                "Change it yourself in Control, Settings.", false, 0, info = true) }
            else if (maker <= 0) out += Advice(k, title, s.value, null,
                "This is the factory value for the selected battery type. Enter the maker's figure in Settings, Battery to compare.", "Not advised.", "", false, 9, info = true)
        }

        // 10. AC input range
        st.get("ac_input_range")?.let { s ->
            val weak = window.sumOf { it.weakGridMin }
            val appliance = s.value.contains("appliance", true)
            if (!appliance && enough && weak >= 60) s.optText("appliance")?.let { adv ->
                out += Advice(s.key, "AC input range", s.value, adv,
                    "The grid was between ${p.grid.appLow.toInt()} and ${p.grid.upsLow.toInt()} V for about ${weak.toInt()} minutes. UPS mode treats that as an outage; Appliance mode accepts it.",
                    "Weak grid: ${weak.toInt()} min in ${have} days.", "Cost: appliances see worse grid power.", false, 9)
            } else if (appliance && enough && weak < 1.0) s.optText("ups")?.let { adv ->
                out += Advice(s.key, "AC input range", s.value, adv, "UPS mode protects appliances. The grid was not weak in the last $have days.",
                    "No weak grid in $have days.", "Cost: none.", false, 9)
            }
        }

        return out.sortedWith(compareBy({ it.info }, { it.rank })).distinctBy { it.key + "|" + it.advised }
    }

    /** Short sentence for the Advice tab headline. */
    fun headline(list: List<Advice>): String {
        val n = list.count { !it.info }
        return when (n) { 0 -> "Settings look good"; 1 -> "1 suggestion for your inverter"; else -> "$n suggestions for your inverter" }
    }
}
