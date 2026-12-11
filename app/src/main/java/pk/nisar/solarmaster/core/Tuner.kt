package pk.nisar.solarmaster.core

import pk.nisar.solarmaster.data.Setting
import java.time.LocalDate
import kotlin.math.abs

/** One decision of a tuning run. [status] says what happened to it. */
data class TunerDecision(
    val key: String, val label: String, val from: String, val to: String,
    val reason: String, val data: String, val auto: Boolean, val status: String
)

/** One tuning run: the period, the key numbers and every decision. */
data class TunerReport(
    val time: Long, val periodFrom: String, val periodTo: String, val days: Int, val enough: Boolean,
    val fullDays: Int, val fullOf: Int, val lowestV: Double, val outages: Int, val outageMin: Long, val solarUnits: Double,
    val applyMode: Boolean, val decisions: List<TunerDecision>, val checkDone: String = ""
)

/**
 * The 15-day tuner. It uses the advisor's rules (one set of rules), then limits what may happen by itself:
 * only five settings may change automatically, at most 3 per run, one step each, never a setting the owner changed since the last run.
 * Charging voltages, battery type, AC input range and output voltage are never changed.
 */
object Tuner {
    const val STATUS_SUGGESTED = "Suggested (report only)"
    const val STATUS_APPLY = "Will be applied"
    const val STATUS_APPROVE = "Needs your approval"
    const val STATUS_MANUAL = "Left alone: you changed it"
    const val STATUS_NEXT = "Next run (3 changes at most per run)"
    const val STATUS_APPLIED = "Applied"
    const val STATUS_NOT_CONFIRMED = "Sent, not confirmed"
    const val STATUS_FAILED = "Not sent"
    const val STATUS_KEPT = "Kept after the 3-day check"
    const val STATUS_RESTORED = "Restored after the 3-day check"

    /** Settings the tuner may change by itself. Everything else is only proposed. */
    val autoKeys = setOf("ac_charging_current", "charger_source_priority", "overload_restart", "over_temperature_restart", "overload_bypass")
    /** Never touched, not even proposed as a change: advice text only. */
    val neverKeys = setOf("bulk_charging_volt", "float_charging_volt", "battery_equalization_volt", "battery_type", "ac_input_range", "output_volt")
    const val MAX_PER_RUN = 3
    const val MIN_DAYS = 10

    // Accept a plain non-negative decimal and an optional A/V suffix, never strip signs or arbitrary characters.
    private val numeric = Regex("""^\s*(\d+(?:\.\d+)?)\s*(?:[aAvV])?\s*$""")
    private fun num(v: String?) = v?.let { numeric.matchEntire(it)?.groupValues?.get(1)?.toDoubleOrNull() }
        ?.takeIf { it.isFinite() && it >= 0 }

    /** Moves one step from [s]'s value toward [target]: the neighbouring option, never further. Text options are taken as they are. */
    fun oneStep(s: Setting, target: String): String? {
        val cur = num(s.value); val t = num(target)
        if (cur == null || t == null || s.options.none { num(it) != null }) return if (target in s.options) target else null
        val nums = s.options.mapNotNull { o -> num(o)?.let { o to it } }.sortedBy { it.second }
        val next = if (t > cur) nums.firstOrNull { it.second > cur + 1e-9 } else nums.lastOrNull { it.second < cur - 1e-9 }
        next ?: return null
        // never pass the target
        return if ((t > cur && next.second > t + 1e-9) || (t < cur && next.second < t - 1e-9)) target.takeIf { it in s.options } else next.first
    }

    /** Inside the system profile's limits? */
    fun withinProfile(key: String, value: String, p: SystemProfile): Boolean {
        if (key !in setOf("ac_charging_current", "max_charging_current", "battery_cut-off_volt")) return true
        val v = num(value) ?: return false
        return when (key) {
            "ac_charging_current" -> v >= 0 && v <= p.chargeCeilingA + 0.01 && v <= p.maxChgA
            "max_charging_current" -> v >= 0 && v <= p.maxChgA && v <= p.chargeCeilingA + 0.01   // never above the owner/maker ceiling (audit A35)
            "battery_cut-off_volt" -> v >= p.cutoffMinV && v <= p.cutoffMaxV
            else -> true
        }
    }

    /**
     * Turns the advisor's advice into decisions. [ownerChanged] are settings that differ from what the last run left behind.
     * With [applyMode] false every decision is only a suggestion.
     */
    fun plan(inp: AdviceInput, ownerChanged: Set<String>, applyMode: Boolean): List<TunerDecision> {
        val settings = inp.settings.associateBy { it.key }
        var autos = 0
        val out = ArrayList<TunerDecision>()
        for (a in Advisor.advise(inp)) {
            if (a.info || a.advised == null || !a.oneTap || a.key in neverKeys) continue
            val s = settings[a.key] ?: continue
            val auto = a.key in autoKeys
            val step = if (auto) oneStep(s, a.advised) else a.advised
            if (step == null || step == s.value) continue
            if (!withinProfile(a.key, step, inp.profile) || (s.options.isNotEmpty() && step !in s.options)) continue
            val status = when {
                a.key in ownerChanged -> STATUS_MANUAL
                !auto -> STATUS_APPROVE
                !applyMode -> STATUS_SUGGESTED
                autos >= MAX_PER_RUN -> STATUS_NEXT
                else -> { autos++; STATUS_APPLY }
            }
            out += TunerDecision(a.key, a.title, s.value, step, a.reason, a.data, auto, status)
        }
        return out
    }

    /** Settings the owner changed (by hand, on the inverter or in the app) since the run left them as they were. */
    fun ownerChanged(snapshotAfterRun: Map<String, String>, now: List<Setting>): Set<String> =
        now.filter { s -> snapshotAfterRun[s.key]?.let { it != s.value } == true }.map { it.key }.toSet()

    /** Is this day a tuning day? The 1st and the 15th after 10:00, or a missed run more than 16 days old. */
    fun due(today: LocalDate, hour: Int, lastRun: String): Boolean {
        if (hour < 10) return false
        if (lastRun == today.toString()) return false
        if (today.dayOfMonth == 1 || today.dayOfMonth == 15) return true
        val last = runCatching { LocalDate.parse(lastRun) }.getOrNull() ?: return false
        return last.plusDays(16).isBefore(today)
    }

    /**
     * Three days after a run: compare the three days before with the three days after. Returns the reason the battery got worse, or null.
     * Worse means more battery-low events, or the lowest battery voltage dropped by 0.5 V or more.
     */
    fun healthWorse(before: List<DayStat>, after: List<DayStat>, lowBefore: Int, lowAfter: Int): String? {
        if (lowAfter > lowBefore) return "Battery low happened $lowAfter time(s) in the 3 days after, $lowBefore before."
        val b = before.filter { it.samples >= 20 }.minOfOrNull { it.minV }
        val a = after.filter { it.samples >= 20 }.minOfOrNull { it.minV }
        if (b != null && a != null && a < b - 0.5) return "The lowest battery voltage fell from ${"%.1f".format(java.util.Locale.US, b)} V to ${"%.1f".format(java.util.Locale.US, a)} V."
        return null
    }

    /** One line about yesterday against the average of the days before it. */
    fun dailyLine(date: String, day: DayStat?, solarUnits: Double?, gridUnits: Double?, avgSolar: Double?, avgGrid: Double?): String {
        val parts = ArrayList<String>()
        if (day != null) {
            parts += if (day.reachedFull) "battery full for ${(day.fullMin / 60).let { "%.1f".format(java.util.Locale.US, it) }} h" else "battery did not reach full"
            parts += "lowest ${"%.1f".format(java.util.Locale.US, day.minV)} V"
        }
        if (solarUnits != null) parts += "solar ${"%.1f".format(java.util.Locale.US, solarUnits)} units" + (avgSolar?.let { " (average ${"%.1f".format(java.util.Locale.US, it)})" } ?: "")
        if (gridUnits != null) parts += "grid ${"%.1f".format(java.util.Locale.US, gridUnits)} units" + (avgGrid?.let { " (average ${"%.1f".format(java.util.Locale.US, it)})" } ?: "")
        return if (parts.isEmpty()) "$date: no data" else "$date: " + parts.joinToString(", ") + "."
    }

    // ---- storage of reports as text ----
    private const val F = '\u001f'
    private fun c(s: String) = s.replace(F, ' ').replace('\n', ' ').replace('\u001d', ' ')

    fun encode(list: List<TunerReport>): String = list.take(24).joinToString("\u001d") { r ->
        (listOf("R", r.time, r.periodFrom, r.periodTo, r.days, r.enough, r.fullDays, r.fullOf, r.lowestV, r.outages, r.outageMin, r.solarUnits, r.applyMode, c(r.checkDone)) .joinToString(F.toString())) +
            r.decisions.joinToString("") { d -> "\n" + listOf("D", c(d.key), c(d.label), c(d.from), c(d.to), c(d.reason), c(d.data), d.auto, c(d.status)).joinToString(F.toString()) }
    }

    fun decode(text: String): List<TunerReport> = text.split("\u001d").filter { it.isNotBlank() }.mapNotNull { block ->
        val lines = block.lines().filter { it.isNotBlank() }
        val h = lines.firstOrNull()?.split(F) ?: return@mapNotNull null
        if (h.size < 14 || h[0] != "R") return@mapNotNull null
        val ds = lines.drop(1).mapNotNull { l -> val p = l.split(F); if (p.size < 9 || p[0] != "D") null else TunerDecision(p[1], p[2], p[3], p[4], p[5], p[6], p[7] == "true", p[8]) }
        TunerReport(h[1].toLongOrNull() ?: 0, h[2], h[3], h[4].toIntOrNull() ?: 0, h[5] == "true", h[6].toIntOrNull() ?: 0, h[7].toIntOrNull() ?: 0,
            h[8].toDoubleOrNull() ?: 0.0, h[9].toIntOrNull() ?: 0, h[10].toLongOrNull() ?: 0, h[11].toDoubleOrNull() ?: 0.0, h[12] == "true", ds, h[13])
    }

    fun encodeSnapshot(m: Map<String, String>) = m.entries.joinToString("\n") { c(it.key) + F + c(it.value) }
    fun decodeSnapshot(t: String): Map<String, String> = t.lines().mapNotNull { val p = it.split(F); if (p.size == 2) p[0] to p[1] else null }.toMap()

    /** The owner may switch "apply" on only after two reports exist and only when the last run had enough data. */
    fun mayEnableApply(reports: List<TunerReport>): Boolean = reports.size >= 2 && reports.any { it.enough }
}
