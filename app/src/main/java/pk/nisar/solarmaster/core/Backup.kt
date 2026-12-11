package pk.nisar.solarmaster.core

import pk.nisar.solarmaster.data.DayUsage
import java.util.Locale

/** Pure helpers for CSV export and for the backup file (plain text, so it can be tested and read by a person). */
object Backup {
    const val HEADER = "SOLARMASTER-BACKUP 1"
    private const val F = '\u001f'
    private val portableKeys = setOf("meter_name_0","meter_name_1","name_a","name_b","live",
        "poll_sec","rate","reading_day","switch_a","switch_b","pump_month","limit","intent_mode")

    fun portableValue(key: String, value: Any?): Boolean = when(key) {
        "meter_name_0","meter_name_1","name_a","name_b" -> value is String &&
            value.length in 1..80 && value.none { it.isISOControl() }
        "live" -> value is Boolean
        "intent_mode" -> value is String && value in setOf("AUTO", "KEEP_ON", "KEEP_OFF")
        "poll_sec" -> value is Int && value in 30..600
        "reading_day","switch_a","switch_b" -> value is Int && value in 1..31
        "rate","pump_month","limit" -> value is Float && value.isFinite() && value >= 0
        else -> false
    }

    fun csv(days: List<DayUsage>): String {
        val sb = StringBuilder("date,solar_units,solar_to_battery,grid_to_battery,battery_to_load,grid_to_load,total_load,peak_solar_w,peak_load_w,grid_units\n")
        for (d in days.sortedBy { it.date }) {
            sb.append(d.date).append(',')
            sb.append(listOf(d.pv, d.pvBatt, d.gridBatt, d.battLoad, d.gridLoad, d.outLoad, d.peakPv, d.peakLoad, d.gridUnits)
                .joinToString(",") { String.format(Locale.US, "%.3f", it) }).append('\n')
        }
        return sb.toString()
    }

    fun includePref(key: String) = key in portableKeys

    /** Typed line: P<F>key<F>type<F>value, type S=string I=int L=long F=float B=boolean. */
    fun encode(prefs: Map<String, Any?>, days: List<DayUsage>): String {
        val sb = StringBuilder(HEADER).append('\n')
        for ((k, v) in prefs.toSortedMap()) {
            if (!portableValue(k,v) || v == null) continue
            val (t, s) = when (v) {
                is Boolean -> "B" to v.toString()
                is Int -> "I" to v.toString()
                is Long -> "L" to v.toString()
                is Float -> "F" to v.toString()
                is String -> "S" to v.replace('\n', '\u001e')
                else -> continue
            }
            sb.append("P").append(F).append(k).append(F).append(t).append(F).append(s).append('\n')
        }
        for (d in days.sortedBy { it.date }) sb.append("D").append(F).append(d.date).append(F)
            .append(listOf(d.pv, d.pvBatt, d.gridBatt, d.battLoad, d.gridLoad, d.outLoad, d.peakPv, d.peakLoad).joinToString(",")).append('\n')
        return sb.toString()
    }

    data class Decoded(val prefs: Map<String, Any>, val days: List<DayUsage>)

    /** Returns null when the text is not a Solar Master backup. */
    fun decode(text: String): Decoded? {
        val lines = text.lines()
        if (lines.firstOrNull()?.trim() != HEADER) return null
        val prefs = LinkedHashMap<String, Any>()
        val days = ArrayList<DayUsage>()
        for (line in lines.drop(1)) {
            val p = line.split(F)
            if (p.isEmpty()) continue
            if (p[0] == "P" && p.size >= 4) {
                val k = p[1]
                if (!includePref(k)) continue
                val v = p[3]
                val value: Any? = when (p[2]) {
                    "B" -> v.toBooleanStrictOrNull()
                    "I" -> v.toIntOrNull()
                    "L" -> v.toLongOrNull()
                    "F" -> v.toFloatOrNull()
                    "S" -> v.replace('\u001e', '\n')
                    else -> null
                }
                if (value != null && portableValue(k,value)) prefs[k] = value
            } else if (p[0] == "D" && p.size >= 3) {
                val n = p[2].split(",").mapNotNull { it.toDoubleOrNull() }
                if (n.size == 8) days += DayUsage(p[1], n[0], n[1], n[2], n[3], n[4], n[5], n[6], n[7])
            }
        }
        return Decoded(prefs, days)
    }
}
